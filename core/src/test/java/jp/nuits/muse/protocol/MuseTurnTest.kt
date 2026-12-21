package jp.nuits.muse.protocol

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MuseTurnTest {
    private val receipt = ChatReceipt("note", "thread")
    private fun event(name: String, id: String, text: String, root: String = "exec",
                      device: String = "desk", ready: Boolean = true, commentary: Boolean = false): JSONObject {
        val p = JSONObject().put("session_id", "thread").put("message_id", id)
            .put("is_thread", true).put("chat_context", JSONObject().put("device_id", device))
            .put("metadata", JSONObject().put("root_message_execution_id", root).put("is_commentary", commentary))
            .put("role", if (id == "note") "user" else "assistant")
            .put("status", if (ready) "completed" else "in_progress").put("display_text_ready", ready)
            .put("display_text", text).put("text", text)
        return JSONObject().put("type", "event").put("event", name).put("payload", p)
    }

    @Test fun historyBindsReceiptBeforeApplyingRowsAndWaitsForEveryDelta() {
        val events = JSONArray()
            .put(event("message.assistant", "wrong", "foreign", root = "different"))
            .put(event("message.assistant", "other", "foreign", device = "phone"))
            .put(event("message.assistant", "c", "hidden", commentary = true))
            .put(event("message.assistant", "first", "First [[hatch_widget:id]]"))
            .put(event("message.user", "note", "hi"))
            .put(event("delta.text_append", "second", "draft"))
        fun turn() = MuseTurn.fromHistory(events, receipt, "desk")
        assertNull(turn()!!.finalText)
        events.put(event("message.assistant", "second", "", ready = false))
        assertNull(turn()!!.finalText)
        events.put(event("delta.message_done", "assistant-msg-second", "Second"))
        assertEquals("First\nSecond", turn()!!.finalText)
        events.put(event("message.assistant", "first", ""))
        assertEquals("Second", turn()!!.finalText)
        events.put(event("message.user", "note", "", root = "conflict"))
        assertNull(turn())
    }

    @Test fun unboundReplyCanBeRetractedAndEmptyRowsDoNotEndTheWait() {
        val turn = MuseTurn(receipt)
        val row = event("message.assistant", "a", "draft")
        turn.feed(row)
        assertFalse(turn.replies.single().bound)
        row.getJSONObject("payload").put("reply_to_message_id", "other")
        turn.feed(row)
        assertTrue(turn.replies.isEmpty())
        val blank = event("message.assistant", "b", "[[hatch_widget:x]]")
        blank.getJSONObject("payload").put("reply_to_message_id", "note")
        turn.feed(blank)
        assertEquals(Long.MAX_VALUE, turn.remainingMs())
        blank.getJSONObject("payload").put("display_text", "hello")
        turn.feed(blank)
        assertTrue(turn.replies.single().bound)
        assertTrue(turn.remainingMs() <= 3000)
    }

    @Test fun ignoredIdsEvictOldestWithoutBreakingALongLivedSubscription() {
        val turn = MuseTurn(receipt)
        for (i in 0..256) {
            val foreign = event("delta.message_start", "r$i", "")
            foreign.getJSONObject("payload").put("parent_message_id", "someone")
            turn.feed(foreign)
        }
        turn.feed(event("delta.message_done", "r0", "oldest"))
        turn.feed(event("delta.message_done", "assistant-msg-r256", "foreign"))
        assertEquals("oldest", turn.finalText)
    }

    @Test fun captionsTrimOnlyWidgetSeparators() {
        assertEquals("ab", caption("a[[hatch_widget:x]]b"))
        assertEquals("a b", caption("a  [[hatch_widget:x]] \t[[hatch_widget:y]] b"))
        assertEquals("a\nb", caption("a \n [[hatch_widget:x]] b"))
        assertEquals("a", caption("a [[hatch_widget:partial"))
        assertEquals("  hello  ", caption("  hello  "))
    }

    @Test fun splitUtf8AndFinalUnterminatedLine() {
        val bytes = ("not-json\n" + event("message.assistant", "one", "日本語") + "\n" +
            event("message.assistant", "two", "最後")).toByteArray()
        val decoder = ChatEvents()
        val texts = mutableListOf<String>()
        fun collect(item: JSONObject) { texts += item.getJSONObject("payload").getString("text") }
        for (byte in bytes) decoder.feed(byteArrayOf(byte), ::collect)
        decoder.finish(::collect)
        assertEquals(listOf("日本語", "最後"), texts)
        assertThrows(IllegalArgumentException::class.java) { decoder.feed(ByteArray(262145), ::collect) }
    }
}
