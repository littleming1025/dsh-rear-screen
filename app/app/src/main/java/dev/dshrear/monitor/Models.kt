package dev.dshrear.monitor

import org.json.JSONArray
import org.json.JSONObject

// ---------------------------------------------------------------------------
// Session list
// ---------------------------------------------------------------------------

data class SessionSummary(
    val sessionId: String,
    val updatedAt: Long,
    val running: Boolean,
    val blank: Boolean,
    val origin: String?,
    val title: String?,
) {
    val isSubagent: Boolean get() = origin == "subagent"

    companion object {
        fun fromJson(o: JSONObject): SessionSummary {
            val values = o.optJSONObject("projections")?.optJSONObject("values")
            return SessionSummary(
                sessionId = o.optString("sessionId"),
                updatedAt = o.optLong("updatedAt"),
                running = o.optBoolean("running"),
                blank = o.optBoolean("blank"),
                origin = o.optString("origin").ifEmpty { null },
                title = values?.optString("title")?.ifEmpty { null },
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Approvals & questions ($events waterfalls)
// ---------------------------------------------------------------------------

data class ApprovalRequest(
    val eventId: String,
    val sessionId: String,
    val toolName: String,
    val callId: String?,
    val reason: String?,
    val displayReason: Map<String, String>,
) {
    fun describe(): String {
        for (locale in listOf("zh", "zh-CN", "en")) {
            displayReason[locale]?.let { return it }
        }
        return reason ?: "允许 $toolName？"
    }

    companion object {
        fun fromWaterfall(eventId: String, agentId: String, req: JSONObject?): ApprovalRequest {
            val display = req?.optJSONObject("displayReason") ?: JSONObject()
            val map = HashMap<String, String>()
            for (key in display.keys()) {
                val v = display.opt(key)
                if (v is String) map[key] = v
            }
            return ApprovalRequest(
                eventId = eventId,
                sessionId = agentId,
                toolName = req?.optString("toolName")?.ifEmpty { null } ?: "tool",
                callId = req?.optString("callId")?.ifEmpty { null },
                reason = req?.optString("reason")?.ifEmpty { null },
                displayReason = map,
            )
        }
    }
}

data class QuestionOption(val label: String, val description: String?)

data class UserQuestion(
    val id: String,
    val question: String,
    val detail: String?,
    val header: String?,
    val options: List<QuestionOption>,
)

data class QuestionRequest(
    val eventId: String,
    val sessionId: String,
    val questions: List<UserQuestion>,
) {
    companion object {
        fun fromWaterfall(eventId: String, agentId: String, req: JSONObject?): QuestionRequest {
            val qs = req?.optJSONArray("questions") ?: return QuestionRequest(eventId, agentId, emptyList())
            val list = (0 until qs.length()).mapNotNull { i ->
                val q = qs.optJSONObject(i) ?: return@mapNotNull null
                val opts = q.optJSONArray("options")
                UserQuestion(
                    id = q.optString("id"),
                    question = q.optString("question"),
                    detail = q.optString("detail").ifEmpty { null },
                    header = q.optString("header").ifEmpty { null },
                    options = if (opts == null) emptyList() else (0 until opts.length()).mapNotNull { j ->
                        val o = opts.optJSONObject(j) ?: return@mapNotNull null
                        QuestionOption(o.optString("label"), o.optString("description").ifEmpty { null })
                    },
                )
            }
            return QuestionRequest(eventId, agentId, list)
        }
    }
}

// ---------------------------------------------------------------------------
// Session log events (session/follow "event" frames)
// ---------------------------------------------------------------------------

data class LogEvent(val seq: Long, val time: Long, val type: String, val data: JSONObject)

// ---------------------------------------------------------------------------
// Engine events delivered to the UI layer
// ---------------------------------------------------------------------------

sealed class EngineEvent

data class EvReady(val clientId: String) : EngineEvent()

data class EvApproval(val req: ApprovalRequest) : EngineEvent()

data class EvQuestion(val req: QuestionRequest) : EngineEvent()

data class EvCancel(val eventId: String) : EngineEvent()

data class EvSessionStatus(val sessionId: String, val running: Boolean) : EngineEvent()

data class EvSessionAdded(val summary: SessionSummary) : EngineEvent()

data class EvSessionRemoved(val sessionId: String) : EngineEvent()

data class EvSnapshot(
    val sessionId: String,
    val title: String?,
    val seedSteps: List<StepItem>,
    val running: Boolean,
    val seedTexts: List<TextBlock> = emptyList(),
) : EngineEvent()

data class EvLog(val sessionId: String, val ev: LogEvent) : EngineEvent()

/** Raw `assistant-stream` frame: type start|chunk|end with its payload. */
data class EvStreamFrame(val sessionId: String, val frame: JSONObject) : EngineEvent()

// ---------------------------------------------------------------------------
// Step feed (rear-screen timeline: what ran / was edited / searched / thought)
// ---------------------------------------------------------------------------

enum class StepStatus { PENDING, OK, FAIL }

data class StepItem(
    val id: String,
    val time: Long,
    val icon: String,
    val title: String,
    val detail: String = "",
    val status: StepStatus = StepStatus.PENDING,
)

/** A block of assistant-visible text (accumulated from `text-delta`), for the rear timeline. */
data class TextBlock(val id: String, val time: Long, val text: String)

/** Turns follow-stream `tool/call` / `tool/result` records into feed steps. */
object Steps {
    fun iconFor(tool: String): String = when {
        tool.contains("pwsh") || tool.contains("powershell") || tool.contains("shell") ||
            tool.contains("bash") || tool.contains("cmd") || tool == "exec" -> "⌨️"
        tool.contains("edit") || tool.contains("write") || tool.contains("patch") -> "✏️"
        tool.contains("read") -> "📖"
        tool.contains("search") -> "🔍"
        tool.contains("glob") || tool.contains("grep") -> "🔎"
        tool.contains("subagent") || tool.contains("task") || tool.contains("agent") -> "🤖"
        tool.contains("web") || tool.contains("fetch") -> "🌐"
        tool.contains("todo") -> "📋"
        else -> "🔧"
    }

    /** Most informative argument of a tool call, for one-line display. */
    fun keyArgFor(tool: String, argsJson: String): String {
        val o = runCatching { JSONObject(argsJson) }.getOrNull()
            ?: return argsJson.take(70).replace('\n', ' ')
        val candidates = when {
            tool.contains("pwsh") || tool.contains("powershell") || tool.contains("shell") ||
                tool.contains("bash") || tool.contains("cmd") || tool == "exec" ->
                listOf("command", "description")
            tool.contains("edit") || tool.contains("write") || tool.contains("patch") ||
                tool.contains("read") -> listOf("file_path", "path", "filePath", "notebook_path")
            tool.contains("search") -> listOf("queries", "query")
            tool == "glob" || tool == "grep" -> listOf("pattern", "path")
            tool.contains("subagent") || tool.contains("task") -> listOf("description", "prompt")
            tool.contains("web") || tool.contains("fetch") -> listOf("url")
            else -> emptyList()
        }
        for (k in candidates) {
            when (val v = o.opt(k)) {
                is String -> if (v.isNotBlank()) return v.replace('\n', ' ').take(80)
                is JSONArray -> {
                    val s = v.optString(0)
                    if (s.isNotBlank()) return s.replace('\n', ' ').take(80)
                }
            }
        }
        for (k in o.keys()) {
            val v = o.opt(k)
            if (v is String && v.isNotBlank()) return "$k ${v.replace('\n', ' ').take(55)}"
        }
        return argsJson.take(70).replace('\n', ' ')
    }

    /** Build a step from a `tool/call` event's data; null when no tool name. */
    fun fromToolCall(seq: Long, time: Long, data: JSONObject): StepItem? {
        val name = data.optString("name").ifEmpty { data.optString("toolName") }
        if (name.isEmpty()) return null
        val args = data.optString("arguments")
        return StepItem(
            id = "call:$seq",
            time = time,
            icon = iconFor(name),
            title = name,
            detail = if (args.isEmpty()) "" else keyArgFor(name, args),
        )
    }

    /** Apply a `tool/result` event to the step list (marks the call OK/FAIL). */
    fun applyResult(steps: MutableList<StepItem>, data: JSONObject) {
        val seqs = data.optJSONArray("sourceEventSeqs")
        val callSeq = if (seqs != null && seqs.length() > 0) seqs.optLong(0) else -1L
        val idx = steps.indexOfLast { it.id == "call:$callSeq" }
        if (idx < 0) return
        val err = data.optJSONObject("error")
        steps[idx] = if (err == null) {
            steps[idx].copy(status = StepStatus.OK)
        } else {
            val reason = err.optString("reason").ifEmpty { err.optString("code") }.ifEmpty { "失败" }
            steps[idx].copy(status = StepStatus.FAIL, detail = reason.take(70))
        }
    }
}
