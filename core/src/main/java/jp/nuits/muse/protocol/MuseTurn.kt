package jp.nuits.muse.protocol

import org.json.JSONArray
import org.json.JSONObject

data class ChatReceipt(val messageId: String, val sessionId: String?)
data class ChatReply(val messageId: String, val text: String, val done: Boolean, val bound: Boolean = false)

internal fun JSONObject.string(key: String) = (opt(key) as? String)?.takeIf { it.isNotEmpty() }
private fun String.bare() = removePrefix("assistant-msg-")
private fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

private fun JSONObject.finalText(id: String): String? {
    (opt("display_text") as? String)?.let { return it }
    (opt("transcript") as? String)?.let { return it }
    val row = optJSONObject("transcript")?.optJSONArray("messages")?.objects()?.lastOrNull {
        it.string("role") == "assistant" && it.string("id")?.bare() == id
    }
    return row?.optJSONArray("content")?.objects()?.mapNotNull {
        if (it.string("type") == "text" && !it.string("recipient")?.trim().equals("commentary", true))
            it.string("text") else null
    }?.joinToString("\n") ?: string("content")
}

private val controls = Regex("""[\x00-\x08\x0b-\x1f\x7f-\x9f\ud800-\udfff]""")

internal fun caption(text: String): String {
    val marker = "[[hatch_widget:"
    var start = text.indexOf(marker)
    if (start < 0) return text
    val out = StringBuilder()
    var from = 0
    while (start >= 0) {
        out.append(text, from, start)
        var space = false
        var line = false
        while (out.isNotEmpty() && out.last() in " \r\n\t") {
            if (out.last() == '\n') line = true
            space = true
            out.setLength(out.length - 1)
        }
        val end = text.indexOf("]]", start + marker.length)
        if (end < 0) return out.toString()
        from = end + 2
        while (from < text.length && text[from] in " \r\n\t") {
            if (text[from++] == '\n') line = true
            space = true
        }
        if (space && out.isNotEmpty() && from < text.length) out.append(if (line) '\n' else ' ')
        start = text.indexOf(marker, from)
    }
    return out.append(text, from, text.length).toString()
}

/** A single acknowledged request. Feed chat events in order on one coroutine. */
class MuseTurn(private val receipt: ChatReceipt) {
    private val byId = linkedMapOf<String, ChatReply>()
    private val ignored = mutableSetOf<String>()
    private val hidden = mutableSetOf<String>()
    private val running = mutableSetOf<String>()
    private var lastChange = System.nanoTime()
    private var busy = false
    private var terminal = false
    val replies: List<ChatReply> get() = byId.values.toList()

    val finalText: String? get() {
        if (byId.isEmpty() || byId.values.any { !it.done }) return null
        return byId.values.map { caption(it.text) }.filter { it.isNotBlank() }.joinToString("\n")
    }

    internal fun remainingMs(): Long {
        if (busy || running.isNotEmpty() || byId.values.any { !it.done }) return Long.MAX_VALUE
        // A blank replacement or a widget-only final can precede the actual answer.
        if (byId.values.none { it.bound && caption(it.text).isNotBlank() } && !terminal) return Long.MAX_VALUE
        val quiet = if (terminal && byId.isNotEmpty()) 1_000 else 3_000
        return quiet - (System.nanoTime() - lastChange) / 1_000_000
    }

    fun feed(event: JSONObject) {
        if (event.string("type") != "event") return
        val payload = event.optJSONObject("payload") ?: return
        val session = payload.string("session_id") ?: event.string("session_id")
        if (session != null && receipt.sessionId != null && session != receipt.sessionId) return
        update(event, payload, history = false)
    }

    private fun update(event: JSONObject, p: JSONObject, history: Boolean) {
        val name = event.string("event") ?: if (history) "message.assistant" else return
        val rawId = p.string("message_id") ?: event.string("message_id") ?: p.string("id")
        val id = rawId?.bare()
        val parent = p.string("reply_to_message_id") ?: p.string("parent_message_id")
        if (!history && parent != null && parent != receipt.messageId && parent.bare() !in byId) {
            if (id != null && id != parent.bare() && (name.startsWith("delta.") || name == "message.assistant")) {
                if (id !in byId || byId[id]?.bound == false) {
                    require(id.length <= 512 && ignored.size < 256)
                    byId.remove(id)
                    ignored.add(id)
                }
            }
            return
        }
        if (!history && (name == "agent.status" || name == "task.status")) {
            val status = p.string("status")
            val task = p.string("task_id")
            if (task != null && task.length > 512) return
            if (parent == null && id !in byId && task !in running && sessionUnrelated(p)) return
            if (name == "task.status") {
                terminal = status in setOf("completed", "failed", "errored", "cancelled", "canceled")
                if (task != null) {
                    if (terminal) running.remove(task) else if (status == "running") running.add(task)
                    require(running.size <= 256)
                }
            }
            val activity = p.string("activity_code") ?: status
            busy = !terminal && activity != null && activity !in setOf("idle", "online")
            lastChange = System.nanoTime()
            return
        }
        if (name !in setOf("delta.message_start", "delta.text_append", "delta.message_done", "message.assistant")) return
        if (id.isNullOrEmpty() || p.string("role") == "user") return
        if (id in ignored || (id !in byId && parent?.bare() == id)) return
        require(id.length <= 512 && (id in byId || byId.size < 32))
        val previous = byId[id] ?: ChatReply(rawId, "", false)
        val row = name == "message.assistant"
        val bound = history || previous.bound || parent == receipt.messageId || byId[parent?.bare()]?.bound == true
        if (previous.done && !row) {
            if (bound && !previous.bound) byId[id] = previous.copy(bound = true)
            return
        }
        val commentary = p.optJSONObject("metadata")?.opt("is_commentary") == true ||
            p.string("recipient")?.trim().equals("commentary", true)
        val ready = name == "delta.message_done" || row && if (history)
            p.string("status") == "completed" && (p.opt("display_text_ready") == true || commentary)
        else p.opt("display_text_ready") != false
        if (previous.done && !ready) return
        if (commentary) hidden.add(id) else if (row && ready) hidden.remove(id)
        val text = when {
            id in hidden -> ""
            name == "delta.text_append" -> previous.text + p.string("text").orEmpty()
            row || ready -> p.finalText(id)?.takeIf { ready || it.isNotEmpty() } ?: previous.text
            else -> previous.text
        }.replace(controls, "")
        require(text.toByteArray().size <= 64 * 1024) { "reply exceeds 64 KiB" }
        byId[id] = previous.copy(text = text, done = ready, bound = bound)
        lastChange = System.nanoTime()
    }

    private fun sessionUnrelated(p: JSONObject) =
        receipt.sessionId == null || p.string("session_id") != receipt.sessionId

    companion object {
        /** Only a matching user receipt may establish the execution ID, even if rows arrive out of order. */
        fun fromHistory(events: JSONArray, receipt: ChatReceipt, deviceId: String): MuseTurn? {
            require(!receipt.sessionId.isNullOrBlank() && receipt.messageId.isNotBlank() && deviceId.isNotBlank())
            val rows = events.objects().mapNotNull { event ->
                val p = event.optJSONObject("payload") ?: return@mapNotNull null
                if (p.string("session_id") != receipt.sessionId || p.opt("is_thread") != true ||
                    p.optJSONObject("chat_context")?.string("device_id") != deviceId) return@mapNotNull null
                val root = p.optJSONObject("metadata")?.string("root_message_execution_id") ?: return@mapNotNull null
                Triple(event, p, root)
            }
            val root = rows.filter { (_, p) ->
                p.string("role") == "user" && p.string("message_id") == receipt.messageId
            }.map { it.third }.distinct().singleOrNull() ?: return null
            val turn = MuseTurn(receipt)
            for ((index, entry) in rows.withIndex()) {
                val (event, p, key) = entry
                if (key != root || p.string("role") != "assistant") continue
                if (p.string("message_id") == null && p.string("id") == null &&
                    event.string("event") in setOf(null, "message.assistant")) {
                    // Anonymous history rows are independent and have no usable TTS identifier.
                    val anonymous = JSONObject(p.toString()).put("id", "anonymous-$index")
                    turn.update(event, anonymous, history = true)
                    turn.byId["anonymous-$index"]?.let { turn.byId["anonymous-$index"] = it.copy(messageId = "") }
                } else {
                    turn.update(event, p, history = true)
                }
            }
            return turn
        }
    }
}
