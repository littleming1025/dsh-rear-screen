package dev.dshrear.monitor

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

data class RearUiState(
    val conn: String = "未连接",
    val connected: Boolean = false,
    val authFailed: Boolean = false,
    val sessions: List<SessionSummary> = emptyList(),
    val selectedSessionId: String? = null,
    val pinnedSessionId: String? = null,
    val title: String? = null,
    val running: Boolean = false,
    val turn: Int? = null,
    val step: Int? = null,
    val steps: List<StepItem> = emptyList(),
    /** Assistant-visible text blocks (from `text-delta`), interleaved with steps on the timeline. */
    val texts: List<TextBlock> = emptyList(),
    /** Recent output-token speed in tokens/second (from `usage` stream chunks). */
    val tokenSpeed: Double? = null,
    /** Current context length in tokens (input/prompt tokens from `usage` chunks), if the engine reports it. */
    val contextTokens: Long? = null,
    val approval: ApprovalRequest? = null,
    val question: QuestionRequest? = null,
    val lastEventAt: Long = 0,
    val logLines: List<String> = emptyList(),
)

/**
 * Singleton holding the live engine connection and the derived UI state.
 * The foreground service owns its lifecycle; activities just observe [state].
 */
object RearMonitor {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(RearUiState())
    val state: StateFlow<RearUiState> = _state

    private var client: EngineClient? = null
    private var prefs: Prefs? = null
    private val logLines = ArrayDeque<String>()
    private var refreshJob: Job? = null

    // Step feed state (timeline of actions: tools, approvals, thinking excerpts).
    private val steps = ArrayDeque<StepItem>()
    // Assistant-visible text blocks for the timeline (interleaved with steps by time).
    private val texts = ArrayDeque<TextBlock>()
    private val curText = StringBuilder()
    private var curTextId: String? = null
    private var curTextTime = 0L
    private var textLastPublish = 0L
    private var reasoningActive = false
    private val reasoningText = StringBuilder()
    private var reasoningStepId: String? = null
    // Frozen at the step's creation so a late refresh can't drift the thinking row
    // below newer text blocks (thinking belongs above the reply, dshgo-style).
    private var reasoningStepTime = 0L
    private var reasoningLastPublish = 0L
    // Token-speed tracking: `usage` chunks carry cumulative output tokens; the
    // speed is the delta between consecutive samples over elapsed time.
    private var lastUsageOut: Long? = null
    private var lastUsageAt: Long? = null
    // Activity-based "running": the engine emits no turn/start events, so WORKING is
    // derived from recent stream/log activity (blue ring while active, green when idle).
    @Volatile private var lastActivityAt = 0L
    private var streamStartAt = 0L
    private var idleJob: Job? = null
    private val WORKING_WINDOW_MS = 20_000L
    // Live token-rate estimation, aligned with dshgo's run_pulse.dart: a sliding window
    // over estimateTokens(text) (CJK×0.6 + other×0.3, whitespace excluded — DeepSeek's
    // published rule of thumb), calibrated by a `_scale` factor (real usage ÷ estimate,
    // clamped 0.4..2.5, EMA 0.5/0.5). The engine only sends `usage` once per response (at
    // completion), so DURING generation the speed is the windowed rate × scale.
    private val rateWindowMs = 2500L
    private val rateMinSpanMs = 500L
    private val rateStallAfterMs = 1200L
    private val rateSamples = ArrayDeque<Pair<Long, Double>>()
    private var rateTokenSum = 0.0
    private var burstStart = 0L
    private var lastRateAt = 0L
    private var scale = 1.0
    private var attemptEstimate = 0.0
    private var streamChars = 0L        // kept for the context estimate
    private var charsPerToken = 3.0     // kept for the context estimate
    private var ratioCalibrated = false
    private var lastDeltaAt = 0L
    private var contextBase = -1L
    private var projectionsInFlight = false          // guards against piling up slow RPCs
    private var lastLoggedProjected = -1L            // log throttle for the 2s poll
    private var lastLivePublish = 0L
    /** When set, pushLog also appends here (headless diagnostics via adb). */
    var diagFile: java.io.File? = null

    fun start(context: Context, prefs: Prefs) {
        this.prefs = prefs
        pushLog("RearMonitor.start: ${prefs.baseUrl}")
        stop()
        diagFile = runCatching { java.io.File(context.getExternalFilesDir(null), "monitor.log") }.getOrNull()
        val c = EngineClient(scope, ::pushLog)
        c.baseUrl = prefs.baseUrl
        c.cookieHeader = prefs.cookieHeader()
        c.events = ::onEvent
        c.onAuthFailed = { msg -> _state.update { it.copy(conn = "认证失败：$msg", connected = false, authFailed = true) } }
        c.onLinkLost = { _state.update { it.copy(connected = false, conn = "连接断开，重连中…") } }
        client = c
        _state.update { it.copy(conn = "连接中…", connected = false, authFailed = false) }
        refreshSessions()
        c.connect()
        // Activity-based running ticker: drop WORKING (blue) after the idle window.
        idleJob?.cancel()
        idleJob = scope.launch {
            while (true) {
                delay(2000)
                val now = System.currentTimeMillis()
                val s = _state.value
                if (s.connected && s.running && now - lastActivityAt > WORKING_WINDOW_MS) {
                    _state.update { it.copy(running = false) }
                }
                // Keep the context chip live during generation. dshgo gets projectedTokens
                // pushed over the session/control stream; the rear screen has no such stream,
                // so poll the same projection while a turn is running — otherwise the number
                // only jumps when the whole assistant/message lands (looks delayed).
                if (s.connected && s.running) fetchProjections()
                // Reset the rate estimator after idle so the next response measures
                // fresh, but KEEP the displayed speed/context persistent so the two
                // chips never end up showing only one of them.
                if (lastDeltaAt in 1..(now - 3000)) {
                    rateSamples.clear(); rateTokenSum = 0.0; burstStart = 0L; lastRateAt = 0L
                }
            }
        }
    }

    fun stop() {
        client?.disconnect()
        client = null
        refreshJob?.cancel()
        idleJob?.cancel()
        idleJob = null
        steps.clear()
        texts.clear()
        curText.setLength(0)
        curTextId = null
        reasoningActive = false
        reasoningText.setLength(0)
        reasoningStepId = null
        lastUsageOut = null
        lastUsageAt = null
        streamStartAt = 0
        lastActivityAt = 0
        _state.update {
            it.copy(
                connected = false, conn = "未连接", sessions = emptyList(), selectedSessionId = null,
                title = null, running = false, turn = null, step = null,
                steps = emptyList(), texts = emptyList(), tokenSpeed = null, contextTokens = null,
                approval = null, question = null,
            )
        }
    }

    fun isRunning(): Boolean = client != null

    /** Sessions eligible for the rear-screen pager, most recently updated first. */
    fun displaySessions(): List<SessionSummary> =
        _state.value.sessions.filter { !it.isSubagent && !it.blank }
            .sortedByDescending { it.updatedAt }

    /**
     * Swipe/arrow session paging on the rear card. Manual switch overrides the
     * pin (auto-follow will not re-pin until the next fresh connect).
     */
    fun switchSession(delta: Int) {
        val list = displaySessions()
        if (list.size <= 1) return
        val cur = _state.value.selectedSessionId
        val idx = list.indexOfFirst { it.sessionId == cur }
        val next = if (idx < 0) 0 else (idx + delta).coerceIn(0, list.size - 1)
        val target = list[next]
        if (target.sessionId == cur) {
            pushLog(if (delta > 0) "已是最早的会话" else "已是最新的会话")
            return
        }
        prefs?.clearPin()
        steps.clear()
        texts.clear()
        curText.setLength(0)
        curTextId = null
        reasoningActive = false
        reasoningText.setLength(0)
        reasoningStepId = null
        _state.update {
            it.copy(
                pinnedSessionId = null, selectedSessionId = target.sessionId,
                title = target.title,
                steps = emptyList(), approval = null, question = null,
            )
        }
        client?.follow(target.sessionId)
        pushLog("切换会话 → ${target.title?.take(24) ?: target.sessionId.take(16)} (${next + 1}/${list.size})")
    }

    // -----------------------------------------------------------------------
    // Sessions
    // -----------------------------------------------------------------------

    private fun refreshSessions() {
        // No preemptive cancel: overlapping refreshes are harmless and cancelling an
        // in-flight HTTP call surfaced as "StandaloneCoroutine was cancelled".
        refreshJob = scope.launch {
            try {
                val list = client?.listSessions() ?: return@launch
                pushLog("session/list ok: ${list.size} 个会话")
                applySessions(list)
            } catch (e: Exception) {
                pushLog("session/list 失败: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun applySessions(list: List<SessionSummary>) {
        val visible = list.filter { !it.isSubagent && !it.blank }
        _state.update { it.copy(sessions = visible) }
        selectIfNeeded()
    }

    private fun selectIfNeeded() {
        val s = _state.value
        val visible = s.sessions
        val pinned = s.pinnedSessionId?.ifEmpty { null }
        val target: String? = when {
            pinned != null && visible.any { it.sessionId == pinned } -> pinned
            else -> visible.filter { it.running }.maxByOrNull { it.updatedAt }?.sessionId
                ?: visible.maxByOrNull { it.updatedAt }?.sessionId
        }
        if (target != s.selectedSessionId) {
            steps.clear()
            reasoningActive = false
            reasoningText.setLength(0)
            reasoningStepId = null
            _state.update { it.copy(selectedSessionId = target, title = null, steps = emptyList()) }
            client?.follow(target)
        }
    }

    fun pinSession(id: String?) {
        prefs?.pinnedSessionId = id ?: ""
        _state.update { it.copy(pinnedSessionId = id) }
        selectIfNeeded()
    }

    /** dshgo-aligned context: read the Host projection `contextPressure` via the same
     *  `session/projections` RPC DSH Go uses (`projectedTokens`, falling back to
     *  `pressureTokens`) instead of guessing from stream chars or the per-message total.
     *  This is the number dshgo's context chip shows, so the rear screen matches it. */
    private fun fetchProjections() {
        val sid = _state.value.selectedSessionId ?: return
        val c = client ?: return
        if (projectionsInFlight) return          // never pile up slow RPCs
        projectionsInFlight = true
        scope.launch {
            try {
                val args = JSONObject().put("request", JSONObject().put("sessionId", sid))
                val res = c.rpc("session/projections", args)
                // rpc() already unwraps result.value, so `res` IS {asOfSeq, values:{…}}.
                val values = res.optJSONObject("values")
                if (values == null) {
                    pushLog("projections: 无 values，raw=${res?.toString()?.take(300)}")
                    return@launch
                }
                val cp = values.optJSONObject("contextPressure")
                if (cp == null) {
                    pushLog("projections: 无 contextPressure，raw=${res?.toString()?.take(300)}")
                    return@launch
                }
                val projected = cp.optLong("projectedTokens", -1).takeIf { it >= 0 }
                    ?: cp.optLong("pressureTokens", -1).takeIf { it >= 0 }
                if (projected != null && projected > 0) {
                    // While a stream is actively delivering deltas the live estimate
                    // (publishLiveEstimate) owns the context chip and grows it in real time.
                    // This projection measures context differently (input-side, roughly flat
                    // during a response), so writing it now would yank the chip back and make
                    // it visibly jump between two series. Keep the chip to the estimate while
                    // streaming; adopt the projection only when idle.
                    val streaming = System.currentTimeMillis() - lastDeltaAt < 2500
                    if (!streaming) {
                        contextBase = projected
                        _state.update { it.copy(contextTokens = projected) }
                    }
                    // Log throttled: idleJob polls every 2s while running; only the first
                    // value or a ≥1000-token jump is worth a line (avoids log spam).
                    if (lastLoggedProjected < 0 || kotlin.math.abs(projected - lastLoggedProjected) >= 1000) {
                        lastLoggedProjected = projected
                        pushLog("projections: 上下文=$projected (dshgo 口径${if (streaming) "，流式中不覆盖" else ""})")
                    }
                } else {
                    pushLog("projections: cp 无 projected/pressure，cp=${cp.toString().take(150)}")
                }
            } catch (e: Exception) {
                pushLog("projections fetch failed: ${e.javaClass.simpleName}: ${e.message}")
            }
            projectionsInFlight = false
        }
    }

    // -----------------------------------------------------------------------
    // Event interpretation
    // -----------------------------------------------------------------------

    private fun onEvent(ev: EngineEvent) {
        when (ev) {
            is EvReady -> {
                _state.update { it.copy(connected = true, conn = "已连接", authFailed = false) }
                refreshSessions()
            }
            is EvApproval -> {
                pushLog("审批请求: ${ev.req.toolName} — ${ev.req.describe().take(60)}")
                val sel = _state.value.selectedSessionId
                if (sel == null || ev.req.sessionId == sel) {
                    _state.update { it.copy(approval = ev.req) }
                }
            }
            is EvQuestion -> {
                pushLog("提问请求: ${ev.req.questions.firstOrNull()?.question?.take(50)}")
                val sel = _state.value.selectedSessionId
                if (sel == null || ev.req.sessionId == sel) {
                    _state.update { it.copy(question = ev.req) }
                }
            }
            is EvCancel -> _state.update { s ->
                s.copy(
                    approval = if (s.approval?.eventId == ev.eventId) null else s.approval,
                    question = if (s.question?.eventId == ev.eventId) null else s.question,
                )
            }
            is EvSessionStatus -> {
                val known = _state.value.sessions.any { it.sessionId == ev.sessionId }
                if (ev.running && !known) {
                    // The engine reports a session we don't have starting to run — almost
                    // certainly a fresh session the user just opened. It was filtered out as
                    // blank when the list was last fetched, so re-fetch: now it joins the
                    // pager and selectIfNeeded follows its progress, instead of leaving the
                    // rear screen stuck on the previous session.
                    pushLog("会话开始运行但不在列表，重拉会话列表: ${ev.sessionId.take(12)}")
                    refreshSessions()
                } else {
                    _state.update { s ->
                        s.copy(sessions = s.sessions.map { if (it.sessionId == ev.sessionId) it.copy(running = ev.running) else it })
                    }
                    selectIfNeeded()
                }
            }
            is EvSessionAdded -> {
                pushLog("新会话: ${ev.summary.title ?: ev.summary.sessionId.take(12)}")
                refreshSessions()
            }
            is EvSessionRemoved -> refreshSessions()
            is EvSnapshot -> {
                pushLog("snapshot: title=${ev.title?.take(30)}")
                if (steps.isEmpty() && ev.seedSteps.isNotEmpty()) {
                    steps.addAll(ev.seedSteps)
                    publishSteps()
                    pushLog("步骤: 从 snapshot 恢复 ${steps.size} 条")
                }
                if (texts.isEmpty() && ev.seedTexts.isNotEmpty()) {
                    texts.addAll(ev.seedTexts)
                    publishTexts()
                    pushLog("文字: 从 snapshot 恢复 ${texts.size} 段")
                }
                _state.update { s ->
                    s.copy(
                        title = ev.title ?: s.title,
                        lastEventAt = System.currentTimeMillis(),
                    )
                }
            }
            is EvLog -> handleLog(ev)
            is EvStreamFrame -> handleStreamFrame(ev)
        }
    }

    /** Mark recent activity: drives the activity-based WORKING (blue) state. */
    private fun markActivity() {
        lastActivityAt = System.currentTimeMillis()
        val s = _state.value
        if (s.connected && !s.running) {
            _state.update { it.copy(running = true) }
            // A session (re)starting work after idle counts as a "new trigger": if the user
            // had cleanly exited the rear card (back gesture), bring it back so the new
            // activity is visible. The watchdog re-posts within ~2.5s.
            if (RearScreenActivity.userExitedRear) RearScreenActivity.userExitedRear = false
        }
    }

    private fun handleLog(ev: EvLog) {
        if (ev.sessionId != _state.value.selectedSessionId) return
        markActivity()
        when (ev.ev.type) {
            "tool/call" -> {
                val name = ev.ev.data.optString("name").ifEmpty { ev.ev.data.optString("toolName") }
                if (name.isNotEmpty()) {
                    Steps.fromToolCall(ev.ev.seq, ev.ev.time, ev.ev.data)?.let { step ->
                        upsertStep(step)
                        pushLog("步骤: ${step.icon} $name ${step.detail.take(45)}")
                    }
                    _state.update { it.copy(lastEventAt = System.currentTimeMillis()) }
                }
            }
            "tool/result" -> {
                // Mark the matching tool/call step OK/FAIL (linked via sourceEventSeqs).
                val seqs = ev.ev.data.optJSONArray("sourceEventSeqs")
                val callSeq = if (seqs != null && seqs.length() > 0) seqs.optLong(0) else -1L
                val idx = steps.indexOfLast { it.id == "call:$callSeq" }
                pushLog("tool/result callSeq=$callSeq " + (if (idx >= 0) "命中→标记结束" else "未命中→步骤停PENDING(折叠不触发)"))
                if (idx >= 0) {
                    val err = ev.ev.data.optJSONObject("error")
                    steps[idx] = if (err == null) {
                        steps[idx].copy(status = StepStatus.OK)
                    } else {
                        val reason = err.optString("reason").ifEmpty { err.optString("code") }.ifEmpty { "失败" }
                        pushLog("步骤: 工具失败 ${steps[idx].title}: $reason")
                        steps[idx].copy(status = StepStatus.FAIL, detail = reason.take(70))
                    }
                    publishSteps()
                }
            }
            "session/title" -> {
                val t = ev.ev.data.optString("title").ifEmpty { null }
                if (t != null) _state.update { it.copy(title = t) }
            }
            "assistant/message" -> {
                // The assistant/message event carries the real TokenUsage (inputTokens = the
                // current context size; totalTokens when present). Adopt it so the context chip
                // tracks the engine — including right after a compaction shrinks the context,
                // instead of waiting for the next response's stream `usage` chunk. Also resets
                // contextBase so the live estimate grows from the true post-compaction size.
                val usage = ev.ev.data.optJSONObject("usage")
                if (usage != null) {
                    val input = usage.optLong("inputTokens", -1)
                    val total = usage.optLong("totalTokens", -1)
                    val ctx = if (total >= 0) total else input
                    if (ctx > 0) {
                        contextBase = ctx
                        _state.update { it.copy(contextTokens = ctx) }
                        pushLog("assistant/message usage → 上下文=$ctx (input=$input total=$total)")
                    }
                }
                // Then pull the authoritative dshgo-aligned context from the Host projection.
                fetchProjections()
            }
            "compaction/start", "compaction/summary", "compaction/end", "compaction/prune" -> {
                // The engine compacted/pruned the context. Log the payload (diagnostics); the
                // context chip is corrected by the assistant/message usage that follows.
                pushLog("compaction: ${ev.ev.type} data=${ev.ev.data?.toString()?.take(180)}")
            }
            "turn/start" -> {
                _state.update { it.copy(running = true, turn = ev.ev.data.optInt("turn", 0).takeIf { v -> v > 0 }) }
                val turn = ev.ev.data.optInt("turn", 0)
                if (turn > 0) {
                    upsertStep(StepItem(id = "turn:${ev.ev.seq}", time = ev.ev.time, icon = "▶", title = "第 $turn 轮"))
                }
            }
            "turn/end" -> {
                _state.update { it.copy(running = false) }
                fetchProjections()
            }
            "approval/asked" -> {
                val id = ev.ev.data.optString("id")
                val tool = ev.ev.data.optString("toolName").ifEmpty { "tool" }
                val reason = ev.ev.data.optString("reason")
                if (id.isNotEmpty()) {
                    upsertStep(StepItem(id = "approval:$id", time = ev.ev.time, icon = "🔐", title = "审批 $tool", detail = reason.take(70)))
                }
            }
            "approval/decided" -> {
                val id = ev.ev.data.optString("id")
                val outcome = ev.ev.data.opt("outcome")?.toString() ?: ""
                val allowed = outcome.contains("allow", ignoreCase = true)
                val idx = steps.indexOfLast { it.id == "approval:$id" }
                if (idx >= 0) {
                    steps[idx] = steps[idx].copy(
                        status = if (allowed) StepStatus.OK else StepStatus.FAIL,
                        title = steps[idx].title + if (allowed) " ✓" else " ✗",
                    )
                    publishSteps()
                }
            }
        }
    }

    private fun handleStreamFrame(ev: EvStreamFrame) {
        if (ev.sessionId != _state.value.selectedSessionId) return
        val frame = ev.frame
        when (frame.optString("type")) {
            "start" -> {
                markActivity()
                finalizeText()           // a new attempt closes any open text block
                endReasoning()           // and any open reasoning burst
                lastUsageOut = null
                lastUsageAt = null
                streamChars = 0          // fresh rate-estimation baseline per response
                rateSamples.clear(); rateTokenSum = 0.0; burstStart = 0L; lastRateAt = 0L
                attemptEstimate = 0.0
                lastDeltaAt = 0L
                contextBase = _state.value.contextTokens ?: -1L
                streamStartAt = frame.optLong("time").takeIf { it > 0 } ?: System.currentTimeMillis()
                val turn = frame.optInt("turn")
                val step = frame.optInt("step")
                _state.update { s ->
                    s.copy(
                        turn = if (turn > 0) turn else s.turn,
                        step = if (step > 0) step else s.step,
                        lastEventAt = System.currentTimeMillis(),
                    )
                }
            }
            "chunk" -> {
                val chunk = frame.optJSONObject("chunk") ?: return
                markActivity()
                when (chunk.optString("type")) {
                    "reasoning-delta" -> {
                        val text = chunk.optString("text")
                        if (text.isNotEmpty()) onReasoningDelta(text)
                    }
                    "text-delta" -> {
                        endReasoning()
                        val text = chunk.optString("text")
                        if (text.isNotEmpty()) onTextDelta(text, frame.optLong("time"))
                    }
                    "block-end" -> {
                        val blockType = chunk.optJSONObject("block")?.optString("blockType")
                        if (blockType == "reasoning") endReasoning()
                        if (blockType == "text" || blockType == "message") finalizeText()
                    }
                    "finish" -> {
                        endReasoning()
                        finalizeText()
                    }
                    "usage" -> {
                        chunk.optJSONObject("usage")?.let { onUsageChunk(it, frame.optLong("time")) }
                    }
                }
            }
            "end" -> {
                endReasoning()
                finalizeText()
            }
        }
    }

    /** Close the open reasoning burst: flip the flag AND mark the 💭 step finished, so the
     *  rear view can auto-collapse it once the reply (text) takes over. Without this the
     *  thinking step stays PENDING forever and never folds when the session ends on text. */
    private fun endReasoning() {
        reasoningActive = false
        val id = reasoningStepId ?: return
        val idx = steps.indexOfFirst { it.id == id }
        if (idx >= 0 && steps[idx].status == StepStatus.PENDING) {
            steps[idx] = steps[idx].copy(status = StepStatus.OK)
            publishSteps()
        }
    }

    /** Accumulate assistant-visible text into the current block (streamed to the timeline). */
    private fun onTextDelta(text: String, frameTime: Long) {
        val now = System.currentTimeMillis()
        if (curTextId == null) {
            curTextId = "text:${frameTime.takeIf { it > 0 } ?: now}"
            curTextTime = frameTime.takeIf { it > 0 } ?: now
            curText.setLength(0)
        }
        curText.append(text)
        trackDelta(text, frameTime)
        if (now - textLastPublish > 250) {
            textLastPublish = now
            publishTexts()
        }
    }

    /** Close the current text block (if any) and push it onto the timeline. */
    private fun finalizeText() {
        val id = curTextId
        val body = curText.toString().trim()
        curText.setLength(0)
        curTextId = null
        if (id != null && body.isNotEmpty()) texts.addLast(TextBlock(id, curTextTime, body))
        publishTexts()
    }

    /** Publish finalized text blocks plus the live partial block. */
    private fun publishTexts() {
        val list = ArrayList(texts)
        val partialId = curTextId
        if (partialId != null && curText.isNotEmpty()) {
            list.add(TextBlock(partialId, curTextTime, curText.toString()))
        }
        _state.update { it.copy(texts = list) }
    }

    /**
     * Token estimate for a streamed delta, matching dshgo's `estimateTokens`: CJK
     * (Chinese/Japanese/Korean, incl. extension B+ surrogate pairs) counts 0.6, every
     * other non-whitespace code point 0.3, whitespace excluded. Used only for speed,
     * never for billing.
     */
    private fun estimateTokens(text: String): Double {
        var cjk = 0
        var other = 0
        for (r in text.codePoints().toArray()) {
            if (r <= 0x20 || r == 0x3000) continue
            if ((r in 0x3400..0x9FFF) || (r in 0xF900..0xFAFF) || (r in 0x3040..0x30FF) ||
                (r in 0xAC00..0xD7A3) || (r in 0x20000..0x3FFFF)
            ) cjk++ else other++
        }
        return cjk * 0.6 + other * 0.3
    }

    /** Sliding-window rate meter (port of dshgo's TokenRateMeter): samples of (time, tokens). */
    private fun meterAdd(at: Long, tokens: Double) {
        if (tokens <= 0) return
        val last = lastRateAt
        if (last == 0L || at - last > rateStallAfterMs) burstStart = at
        val whenAt = if (last != 0L && at < last) last else at
        rateSamples.addLast(Pair(whenAt, tokens))
        rateTokenSum += tokens
        lastRateAt = whenAt
    }

    /** Rate at [now]: tokens inside the window ÷ window span; 0 when stalled or empty. */
    private fun meterRateAt(now: Long): Double {
        val last = lastRateAt
        if (last == 0L || now - last > rateStallAfterMs) return 0.0
        val from = now - rateWindowMs
        while (rateSamples.isNotEmpty() && rateSamples.first().first < from) {
            rateTokenSum -= rateSamples.first().second
            rateSamples.removeFirst()
        }
        if (rateSamples.isEmpty()) {
            rateTokenSum = 0.0
            return 0.0
        }
        val start = if (burstStart > from) burstStart else from
        val span = now - start
        val seconds = (if (span < rateMinSpanMs) rateMinSpanMs else span) / 1000.0
        return (if (rateTokenSum > 0) rateTokenSum else 0.0) / seconds
    }

    /** Calibrate `_scale` against real usage (dshgo `_calibrate`): ratio = real ÷ estimated. */
    private fun calibrateScale(estimated: Double, actual: Long) {
        if (estimated < 40 || actual <= 0) return
        val ratio = (actual / estimated).coerceIn(0.4, 2.5)
        scale = scale * 0.5 + ratio * 0.5
    }

    /** Current speed (tok/s): windowed rate × calibration scale. */
    private fun currentTps(now: Long): Double = meterRateAt(now) * scale

    /** Feed a streamed delta (reasoning or text) into the live rate estimator. */
    private fun trackDelta(text: String, frameTime: Long) {
        val now = System.currentTimeMillis()
        val tokens = estimateTokens(text)
        streamChars += text.length
        lastDeltaAt = now
        if (tokens > 0) {
            attemptEstimate += tokens
            val at = if (frameTime > 0) frameTime else now
            meterAdd(if (at > now) now else at, tokens)
        }
        if (now - lastLivePublish > 1000) {  // refresh the speed/context chips ~1x per second
            lastLivePublish = now
            publishLiveEstimate()
        }
    }

    /** Publish the live estimated speed + context (during generation, before real usage). */
    private fun publishLiveEstimate() {
        val tps = currentTps(System.currentTimeMillis())
        val cpt = charsPerToken.coerceIn(1.0, 8.0)
        val estCtx = if (contextBase >= 0) contextBase + (streamChars / cpt).toLong() else -1L
        _state.update {
            it.copy(
                tokenSpeed = if (tps > 0.5) tps else it.tokenSpeed,
                contextTokens = if (estCtx > 0) estCtx else it.contextTokens,
            )
        }
    }

    /** Token speed + context length from a `usage` chunk. The engine sends ONE usage
     *  chunk per response (at completion) carrying that response's outputTokens, so the
     *  speed is the response AVERAGE: outputTokens ÷ (duration since the stream `start`). */
    private fun onUsageChunk(usage: JSONObject, frameTime: Long) {
        val out = usage.optLong("outputTokens")
        val ctx = usage.optLong("totalTokens", -1).takeIf { it >= 0 }
            ?: usage.optLong("inputTokens", -1).takeIf { it >= 0 }
            ?: usage.optLong("contextTokens", -1).takeIf { it >= 0 }
        val t = if (frameTime > 0) frameTime else System.currentTimeMillis()
        // Calibrate the speed `_scale` against this response's real output (dshgo _calibrate),
        // then reset the per-attempt estimate. Also keep chars-per-token for the context est.
        if (out > 0) {
            calibrateScale(attemptEstimate, out)
            attemptEstimate = 0.0
        }
        if (out > 0 && streamChars > 0) {
            val r = (streamChars.toDouble() / out).coerceIn(1.0, 8.0)
            charsPerToken = if (!ratioCalibrated) r else charsPerToken * 0.6 + r * 0.4
            ratioCalibrated = true
        }
        var speed: Double? = null
        val startAt = streamStartAt
        if (out > 0 && startAt >= 1 && startAt < t && t - startAt >= 500) {
            val s = out * 1000.0 / (t - startAt)
            if (s > 0.5) speed = s
        }
        if (speed != null || ctx != null) {
            _state.update {
                it.copy(tokenSpeed = speed ?: it.tokenSpeed, contextTokens = ctx ?: it.contextTokens)
            }
        }
        if (speed != null) pushLog("token speed: ${Math.round(speed)} tok/s (out $out / ${t - startAt}ms, ${Math.round(charsPerToken * 10) / 10.0} ch/tok)")
    }

    /**
     * Reasoning deltas no longer stream into a raw tail; instead a single
     * "💭 思考" step shows a short excerpt of what is being thought (the gist
     * is usually in the first sentences). Consecutive bursts within 20s reuse
     * the same step; a new burst after that adds a fresh one.
     */
    private fun onReasoningDelta(text: String) {
        if (!reasoningActive) {
            reasoningActive = true
            reasoningText.setLength(0)
            val last = steps.lastOrNull()
            val reuse = last != null && last.id.startsWith("reasoning:") &&
                System.currentTimeMillis() - last.time < 20_000
            reasoningStepId = if (reuse) last.id else "reasoning:${System.currentTimeMillis()}"
            // Freeze the timeline position at creation so late refreshes can't drift the
            // thinking row below newer text blocks (it belongs above the reply).
            reasoningStepTime = if (reuse) last.time else System.currentTimeMillis()
        }
        reasoningText.append(text)
        trackDelta(text, System.currentTimeMillis())
        // Keep the FULL thinking text — no sliding window. Trimming from the front made the
        // expanded step's content shift underneath a locked reading position (felt like
        // "钉不住") and hid the very start of the step's detail. Full text is append-only:
        // a frozen position stays stable and the reader can always scroll back to the beginning.
        val now = System.currentTimeMillis()
        if (now - reasoningLastPublish > 400) {
            reasoningLastPublish = now
            val body = reasoningText.toString().trim()
            upsertStep(StepItem(id = reasoningStepId ?: return, time = reasoningStepTime, icon = "💭", title = "思考", detail = body))
        }
    }

    private fun summarizeReasoning(s: String): String {
        val t = s.trim().replace('\n', ' ')
        if (t.length <= 90) return t
        val m = Regex("[。！？!?:：]").find(t, 24)
        return if (m != null) t.take(minOf(m.range.last + 1, 90)) else t.take(88) + "…"
    }

    // -----------------------------------------------------------------------
    // Step feed helpers
    // -----------------------------------------------------------------------

    private fun upsertStep(item: StepItem) {
        val idx = steps.indexOfFirst { it.id == item.id }
        if (idx >= 0) steps[idx] = item else steps.addLast(item)
        while (steps.size > 40) steps.removeFirst()
        publishSteps()
    }

    private fun publishSteps() {
        _state.update { it.copy(steps = steps.toList()) }
    }

    // -----------------------------------------------------------------------
    // UI actions
    // -----------------------------------------------------------------------

    fun respondApproval(allow: Boolean) {
        val req = _state.value.approval ?: return
        _state.update { it.copy(approval = null) }
        scope.launch {
            try {
                client?.respondApproval(req.eventId, allow)
                pushLog(if (allow) "已允许一次: ${req.toolName}" else "已拒绝: ${req.toolName}")
            } catch (e: Exception) {
                pushLog("审批回传失败: ${e.message}")
                _state.update { it.copy(approval = req) }
            }
        }
    }

    /** Answer the first question with the given option labels. */
    fun answerQuestion(optionLabels: List<String>) {
        val req = _state.value.question ?: return
        val q = req.questions.firstOrNull() ?: return
        val answers = JSONArray().put(
            JSONObject().put("id", q.id).put("selected", JSONArray(optionLabels)),
        )
        _state.update { it.copy(question = null) }
        scope.launch {
            try {
                client?.answerQuestion(req.eventId, answers)
                pushLog("已回答: ${optionLabels.joinToString("、")}")
            } catch (e: Exception) {
                pushLog("提问回传失败: ${e.message}")
                _state.update { it.copy(question = req) }
            }
        }
    }

    fun rejectQuestion() {
        val req = _state.value.question ?: return
        _state.update { it.copy(question = null) }
        scope.launch {
            try {
                client?.rejectQuestion(req.eventId)
                pushLog("已拒绝对话提问")
            } catch (e: Exception) {
                pushLog("提问回传失败: ${e.message}")
                _state.update { it.copy(question = req) }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Log
    // -----------------------------------------------------------------------

    private fun pushLog(line: String) {
        val verbose = prefs?.verboseLogs ?: true
        if (!verbose) return
        val stamped = "[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $line"
        logLines.addLast(stamped)
        while (logLines.size > 40) logLines.removeFirst()
        runCatching { diagFile?.appendText("$stamped\n", Charsets.UTF_8) }
        _state.update { it.copy(logLines = logLines.toList()) }
    }

    /** Wipe the on-device diagnostic logs (monitor.log + discover.log) and the
     *  in-memory ring buffer. Triggered by the main panel's "clear logs" action. */
    fun clearLogs(context: Context) {
        val dir = context.getExternalFilesDir(null)
        if (dir != null) {
            runCatching { java.io.File(dir, "monitor.log").delete() }
            runCatching { java.io.File(dir, "discover.log").delete() }
        }
        logLines.clear()
        _state.update { it.copy(logLines = emptyList()) }
    }
}
