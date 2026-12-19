package dev.dshrear.monitor

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Client for the DSH engine web API (the same Host that `dsh web` serves and
 * that DSH Go's Flutter client talks to):
 *
 * - unary RPC: `POST /api/<endpoint>` with `{"type":"client-request","rpcId",…,"method","payload":{"args"}}`
 *   answered by `{"type":"server-response","rpcId",…,"result":{"ok":true,"value":…}|{"ok":false,"error"}}`
 * - multiplexed streams over the WebSocket `/api/remote.mux`:
 *   frames `{"type":"open","streamId","endpoint","payload":{"args"}}` and
 *   `{"type":"item"|"end"|"error","streamId",…}`.
 *   The `$events` stream opens every connection generation and starts with a
 *   `ready` item carrying the `clientId` used to answer pending waterfalls
 *   (approvals/questions) via `$events/result`.
 *
 * Wire shape verified against DSH 0.3.0-rc.x and the dsh_client Dart sources
 * (see refs/models.dart, refs/session_api.dart in this repo).
 */
class EngineClient(
    private val scope: CoroutineScope,
    private val log: (String) -> Unit,
    connectTimeoutSec: Long = 10,
    readTimeoutSec: Long = 30,
) {

    private val http = OkHttpClient.Builder()
        // Timeouts configurable so the discovery probe can fail fast on silent ports.
        .followRedirects(false)
        .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
        .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    var baseUrl: String = ""
        set(value) {
            field = value.trim().trimEnd('/')
        }

    /** `name=value` cookie header value, or null. */
    var cookieHeader: String? = null

    var clientId: String? = null
        private set

    var connected: Boolean = false
        private set

    var events: ((EngineEvent) -> Unit)? = null
    var onAuthFailed: ((String) -> Unit)? = null
    var onLinkLost: (() -> Unit)? = null

    private var ws: WebSocket? = null
    private var manuallyClosed = false
    private var reconnectAttempt = 0
    private val backoffMs = longArrayOf(500, 1000, 2000, 4000, 8000, 10000)

    private var eventsStreamId: String? = null
    private var followStreamId: String? = null
    private var followedSession: String? = null

    // -----------------------------------------------------------------------
    // Unary RPC
    // -----------------------------------------------------------------------

    suspend fun rpc(endpoint: String, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val rpcId = UUID.randomUUID().toString()
        val body = JSONObject()
            .put("type", "client-request")
            .put("rpcId", rpcId)
            .put("method", endpoint)
            .put("payload", JSONObject().put("args", args))
        val url = "$baseUrl/api/$endpoint".toHttpUrl()
        val request = Request.Builder()
            .url(url)
            .apply { cookieHeader?.let { header("Cookie", it) } }
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string() ?: ""
            if (resp.code == 401) {
                log("401 from $endpoint: ${text.take(200)}")
                val msg = "401 unauthorized (cookie expired?)"
                onAuthFailed?.invoke(msg)
                throw IOException(msg)
            }
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} for $endpoint: ${text.take(160)}")
            val json = JSONObject(text)
            val result = json.optJSONObject("result") ?: throw IOException("$endpoint: invalid server-response envelope")
            if (result.optBoolean("ok") != true) {
                val err = result.optJSONObject("error")
                throw IOException("$endpoint failed: ${err?.optString("code") ?: "?"} ${err?.optString("message") ?: ""}")
            }
            @Suppress("UNCHECKED_CAST")
            (result.opt("value") as? JSONObject) ?: JSONObject()
        }
    }

    suspend fun listSessions(): List<SessionSummary> {
        val value = rpc("session/list", JSONObject().put("_request", JSONObject()))
        val items = value.optJSONArray("items") ?: return emptyList()
        return (0 until items.length()).mapNotNull { i ->
            items.optJSONObject(i)?.let { SessionSummary.fromJson(it) }
        }
    }

    // -----------------------------------------------------------------------
    // Approvals & questions
    // -----------------------------------------------------------------------

    /** `allowed-once` is a one-shot grant; `rejected` fails the tool call. */
    suspend fun respondApproval(eventId: String, allow: Boolean) {
        val outcome = JSONObject()
            .put("kind", "result")
            .put("value", if (allow) "allowed-once" else "rejected")
        respondHostEvent(eventId, outcome)
    }

    suspend fun answerQuestion(eventId: String, answers: JSONArray) {
        respondHostEvent(
            eventId,
            JSONObject()
                .put("kind", "result")
                .put("value", JSONObject().put("answers", answers)),
        )
    }

    suspend fun rejectQuestion(eventId: String) {
        respondHostEvent(
            eventId,
            JSONObject()
                .put("kind", "rejected")
                .put("error", JSONObject().put("name", "UserQuestionError").put("message", "declined")),
        )
    }

    private suspend fun respondHostEvent(eventId: String, outcome: JSONObject) {
        val cid = clientId ?: throw IOException("not ready: no clientId from \$events yet")
        var attempt = 0
        while (true) {
            try {
                rpc(
                    "\$events/result",
                    JSONObject().put("clientId", cid).put("eventId", eventId).put("outcome", outcome),
                )
                return
            } catch (e: IOException) {
                val stale = e.message?.contains("identifies no active event stream") == true
                if (stale && attempt < 2) {
                    attempt++
                    delay(300)
                    continue
                }
                throw e
            }
        }
    }

    // -----------------------------------------------------------------------
    // Login (launch-token exchange)
    // -----------------------------------------------------------------------

    /**
     * Exchange the engine launch token for the signed browser cookie:
     * `GET /?token=<launch>` → 303 + Set-Cookie. Returns (cookieName, cookieValue).
     */
    suspend fun loginWithToken(token: String): Pair<String, String> = withContext(Dispatchers.IO) {
        val url = "$baseUrl/?token=${java.net.URLEncoder.encode(token, "UTF-8")}".toHttpUrl()
        val request = Request.Builder().url(url).get().build()
        http.newCall(request).execute().use { resp ->
            val setCookie = resp.header("set-cookie")
                ?: throw IOException("login failed: HTTP ${resp.code} without Set-Cookie (wrong token?)")
            val pair = setCookie.substringBefore(';').substringBefore(',')
            val idx = pair.indexOf('=')
            if (idx <= 0) throw IOException("login failed: unparsable Set-Cookie: $setCookie")
            pair.substring(0, idx) to pair.substring(idx + 1)
        }
    }

    // -----------------------------------------------------------------------
    // WebSocket mux
    // -----------------------------------------------------------------------

    fun connect() {
        manuallyClosed = false
        openWs()
    }

    fun disconnect() {
        manuallyClosed = true
        eventsStreamId = null
        followStreamId = null
        followedSession = null
        clientId = null
        ws?.close(1000, null)
        ws = null
        connected = false
    }

    private fun openWs() {
        // A scheduled reconnect must not fire after disconnect()/RearMonitor.stop():
        // otherwise two live connections duplicate every $events frame.
        if (manuallyClosed) return
        if (baseUrl.isEmpty() || cookieHeader == null) {
            log("connect skipped: missing url/cookie")
            return
        }
        // OkHttp's newWebSocket expects an http(s) URL — it performs the WebSocket
        // upgrade itself (a ws:// scheme would throw in HttpUrl.parse).
        val scheme = if (baseUrl.startsWith("https")) "https" else "http"
        val hostPort = baseUrl.removePrefix("http").removePrefix("s").removePrefix("://")
        val wsUrl = "$scheme://$hostPort/api/remote.mux"
        log("ws connecting: $wsUrl")
        val request = Request.Builder()
            .url(wsUrl.toHttpUrl())
            .header("Cookie", cookieHeader!!)
            .build()
        ws = http.newWebSocket(request, wsListener)
    }

    private fun scheduleReconnect() {
        if (manuallyClosed) return
        val d = backoffMs[reconnectAttempt.coerceAtMost(backoffMs.size - 1)]
        reconnectAttempt++
        scope.launch {
            delay(d)
            openWs()
        }
    }

    private val wsListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            reconnectAttempt = 0
            connected = true
            log("ws connected; opening \$events")
            eventsStreamId = UUID.randomUUID().toString()
            webSocket.send(
                JSONObject()
                    .put("type", "open")
                    .put("streamId", eventsStreamId)
                    .put("endpoint", "\$events")
                    .put("payload", JSONObject().put("args", JSONObject()))
                    .toString(),
            )
            followedSession?.let { openFollow(it) }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleFrame(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            connected = false
            log("ws closed: $code $reason")
            onLinkLost?.invoke()
            scheduleReconnect()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            connected = false
            log("ws failure: ${t.javaClass.simpleName}: ${t.message}")
            onLinkLost?.invoke()
            scheduleReconnect()
        }
    }

    private fun handleFrame(text: String) {
        val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (frame.optString("type")) {
            "item" -> {
                val streamId = frame.optString("streamId")
                val value = frame.opt("value")
                when (streamId) {
                    eventsStreamId -> handleEventsItem(value)
                    followStreamId -> handleFollowItem(value)
                }
            }
            "error" -> {
                val err = frame.optJSONObject("error")
                log("stream error ${frame.optString("streamId")}: ${err?.optString("code")} ${err?.optString("message")}")
                if (frame.optString("streamId") == followStreamId) reopenFollowAfterLoss()
            }
            "end" -> {
                if (frame.optString("streamId") == followStreamId) reopenFollowAfterLoss()
            }
        }
    }

    private fun reopenFollowAfterLoss() {
        followStreamId = null
        val session = followedSession ?: return
        scope.launch {
            delay(800)
            if (!manuallyClosed) openFollow(session)
        }
    }

    private fun handleEventsItem(value: Any?) {
        val o = value as? JSONObject ?: return
        when (o.optString("type")) {
            "ready" -> {
                clientId = o.optString("clientId")
                log("\$events ready, clientId=${clientId?.take(8)}…")
                clientId?.let { events?.invoke(EvReady(it)) }
            }
            "emit" -> {
                val args = o.optJSONArray("args") ?: JSONArray()
                when (o.optString("event")) {
                    "api-session/status" -> {
                        if (args.length() >= 2) {
                            events?.invoke(EvSessionStatus(args.optString(0), args.optBoolean(1)))
                        }
                    }
                    "api-session/added" -> {
                        val first = args.opt(0)
                        if (first is JSONObject) events?.invoke(EvSessionAdded(SessionSummary.fromJson(first)))
                    }
                    "api-session/removed" -> {
                        events?.invoke(EvSessionRemoved(args.optString(0)))
                    }
                }
            }
            "waterfall" -> {
                val eventId = o.optString("eventId")
                val agentId = o.optString("agentId")
                val req = o.optJSONObject("request")
                when (o.optString("event")) {
                    "approval/request" -> events?.invoke(EvApproval(ApprovalRequest.fromWaterfall(eventId, agentId, req)))
                    "user-questions/request" -> events?.invoke(EvQuestion(QuestionRequest.fromWaterfall(eventId, agentId, req)))
                }
            }
            "cancel" -> events?.invoke(EvCancel(o.optString("eventId")))
        }
    }

    // -----------------------------------------------------------------------
    // session/follow
    // -----------------------------------------------------------------------

    fun follow(sessionId: String?) {
        if (sessionId == null) {
            followStreamId = null
            followedSession = null
            return
        }
        if (followedSession == sessionId && followStreamId != null) return
        followStreamId = null
        openFollow(sessionId)
    }

    private fun openFollow(sessionId: String) {
        followedSession = sessionId
        followStreamId = UUID.randomUUID().toString()
        val request = JSONObject()
            .put("address", JSONObject().put("kind", "session").put("sessionId", sessionId))
            .put("assistantStream", true)
            .put("maxMessages", 300)
            .put("turnWindow", JSONObject().put("minMessages", 50).put("minTurns", 2))
        val frame = JSONObject()
            .put("type", "open")
            .put("streamId", followStreamId)
            .put("endpoint", "session/follow")
            .put("payload", JSONObject().put("args", JSONObject().put("request", request)))
        val sent = ws?.send(frame.toString()) ?: false
        log("session/follow open for $sessionId (sent=$sent)")
    }

    private fun handleFollowItem(value: Any?) {
        val o = value as? JSONObject ?: return
        val sessionId = followedSession ?: return
        when (o.optString("type")) {
            "snapshot" -> {
                val values = o.optJSONObject("projections")?.optJSONObject("values")
                val title = values?.optString("title")?.ifEmpty { null }
                val records = o.optJSONArray("records") ?: JSONArray()
                val seedSteps = ArrayList<StepItem>()
                val seedTexts = ArrayList<TextBlock>()
                val typeCounts = LinkedHashMap<String, Int>()
                var assistantSample: String? = null
                var userSample: String? = null
                for (i in 0 until records.length()) {
                    val evObj = records.optJSONObject(i)?.optJSONObject("event") ?: continue
                    val seq = evObj.optLong("seq")
                    val time = evObj.optLong("time")
                    val type = evObj.optString("type")
                    val data = evObj.optJSONObject("data") ?: JSONObject()
                    typeCounts[type] = (typeCounts[type] ?: 0) + 1
                    if (assistantSample == null && type == "assistant/message") assistantSample = data.toString().take(300)
                    if (userSample == null && type == "user/message") userSample = data.toString().take(200)
                    when (type) {
                        "tool/call" -> {
                            Steps.fromToolCall(seq, time, data)?.let { step ->
                                seedSteps.add(step)
                            }
                        }
                        "tool/result" -> Steps.applyResult(seedSteps, data)
                        "assistant/message" -> {
                            val content = data.optJSONObject("message")?.optJSONArray("content")
                            if (content != null) {
                                val sb = StringBuilder()
                                for (j in 0 until content.length()) {
                                    val blk = content.optJSONObject(j) ?: continue
                                    if (blk.optString("type") == "text") {
                                        val t = blk.optString("text")
                                        if (t.isNotEmpty()) {
                                            if (sb.isNotEmpty()) sb.append("\n\n")
                                            sb.append(t)
                                        }
                                    }
                                }
                                val txt = sb.toString().trim()
                                if (txt.isNotEmpty()) seedTexts.add(TextBlock("hist:$seq", time, txt))
                            }
                        }
                    }
                }
                log("snapshot records=${records.length()} types=${typeCounts.entries.joinToString(",") { "${it.key}:${it.value}" }}")
                if (assistantSample != null) log("assistant/message sample: $assistantSample")
                if (userSample != null) log("user/message sample: $userSample")
                events?.invoke(EvSnapshot(sessionId, title, seedSteps.takeLast(40), false, seedTexts))
            }
            "event" -> {
                val e = o.optJSONObject("event") ?: return
                events?.invoke(
                    EvLog(
                        sessionId,
                        LogEvent(
                            seq = e.optLong("seq"),
                            time = e.optLong("time"),
                            type = e.optString("type"),
                            data = e.optJSONObject("data") ?: JSONObject(),
                        ),
                    ),
                )
            }
            "assistant-stream" -> {
                val frame = o.optJSONObject("frame") ?: return
                events?.invoke(EvStreamFrame(sessionId, frame))
            }
        }
    }
}
