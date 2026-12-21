package jp.nuits.muse.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChatTurnTest {
    private val user = ChatReceipt("u", "s", "alias", isThread = true)
    private fun event(name: String, id: String? = null, parent: String? = null, text: String? = null,
                      seq: Int? = null, session: String? = "s", status: String? = null, task: String? = null) =
        JSONObject().put("type", "event").put("event", name).put("seq", seq).put("payload", JSONObject()
            .put("session_id", session).put("message_id", id).put("parent_message_id", parent)
            .put("display_text", text).put("text", text).put("status", status).put("task_id", task))

    @Test fun sharedChatCorrelatesSeparateRowAndLiveSequencesAndLetsAnExistingReplyFinish() {
        val reader = ReplyWindow(user, fresh = false)
        reader.feed(event("message.assistant", "earlier", text = "earlier", seq = 1))
        reader.feed(event("task.status", seq = 90, status = "completed"))
        assertNull(reader.turn.terminalStatus)
        reader.feed(event("message.user", "alias", seq = 2))
        reader.feed(event("message.user", "other", seq = 3, session = "elsewhere"))
        reader.feed(event("delta.message_start", "r", seq = 91))
        reader.feed(event("delta.text_append", "r", "r", "ok", 92))
        reader.feed(event("delta.text_append", "r", "r", "replay", 92))
        reader.feed(event("delta.message_start", "no", "foreign", seq = 93))
        reader.feed(event("delta.message_done", "no", text = "foreign", seq = 94))
        reader.feed(event("message.user", "other", seq = 3))
        reader.feed(event("message.user", "alias", seq = 2))
        reader.feed(event("message.assistant", "no2", text = "newer", seq = 4))
        reader.feed(event("delta.message_done", "assistant-msg-r", seq = 95))
        reader.feed(event("message.assistant", "chained", "assistant-msg-r", "more", 5))
        reader.feed(event("task.status", parent = "other", status = "failed"))
        assertNull(reader.turn.terminalStatus)
        assertEquals("ok\nmore", reader.turn.finalText)
        assertTrue(reader.turn.replies.all { it.bound })
        assertTrue(reader.turn.remainingMs() in 1..3000)
    }

    @Test fun idleOnSharedChatAllowsQuietCompletionWithoutAnotherTaskEvent() {
        val reader = ReplyWindow(user, fresh = false)
        reader.feed(event("message.user", "u"))
        reader.feed(event("task.status", status = "running", task = "t"))
        reader.feed(event("message.assistant", "r", text = "done"))
        assertEquals(Long.MAX_VALUE, reader.turn.remainingMs())
        reader.feed(event("agent.status", status = "idle"))
        assertTrue(reader.turn.remainingMs() in 1..3000)
    }

    @Test fun freshSideChatAcceptsParentlessRepliesAndRejectsForeignParents() {
        val reader = ReplyWindow(user, fresh = true)
        reader.feed(event("message.assistant", "no", "other", "foreign"))
        reader.feed(event("message.assistant", "yes", text = "mine"))
        assertEquals("mine", reader.turn.finalText)
        assertTrue(reader.turn.replies.single().bound)
    }

    @Test fun replayScopeRetiresAliasesCanonicalRowsTasksAndIdleEventsWithinDedicatedChat() {
        val scope = ReplayScope()
        val first = MuseTurn("s", ownsChat = true, replayScope = scope)
        first.feed(event("message.assistant", "r", "alias", "first"))
        first.feed(event("task.status", status = "running", task = "t"))
        first.acknowledge(user)
        assertEquals("first", first.finalText)
        first.retire()
        scope.observeIdle(event("message.assistant", "idle", text = "idle"), "s")
        scope.observeIdle(event("message.assistant", "other", session = "elsewhere"), "s")
        scope.retireRequest(ChatReceipt("stop", "s"))
        val next = MuseTurn("s", ownsChat = true, replayScope = scope)
        next.feed(event("delta.message_done", "assistant-msg-r", text = "repeat"))
        next.feed(event("message.assistant", "child", "alias", "repeat"))
        next.acknowledge(ChatReceipt("u2", "s", isThread = true))
        next.feed(event("message.assistant", "new", "stop", "not mine"))
        next.feed(event("message.assistant", "idle", text = "not mine"))
        next.feed(event("message.assistant", "absent", text = "missing", session = null))
        next.feed(event("task.status", status = "running", task = "t"))
        next.feed(event("message.assistant", "t", "u2", "second"))
        next.feed(event("message.assistant", "other", "t", "also"))
        next.feed(event("task.status", status = "completed", task = "foreign"))
        assertNull(next.terminalStatus)
        next.feed(event("task.status", parent = "u2", status = "completed"))
        assertTrue(next.complete())
        assertEquals("second\nalso", next.finalText)
        assertTrue(next.replies.all { it.bound })
    }

    @Test fun followUpBuffersUntilAckAndRemembersParentOfAnEarlierStart() {
        val turn = MuseTurn("s", ownsChat = true)
        turn.acknowledge(user)
        turn.feed(event("message.assistant", "r", "u", "initial"))
        turn.feed(event("task.status", parent = "u", status = "completed"))
        assertTrue(turn.complete())
        turn.expectFollowUp()
        assertFalse(turn.complete())
        assertNull(turn.finalText)
        turn.feed(event("delta.message_start", "detail", "u2"))
        turn.acknowledge(ChatReceipt("u2", "s", isThread = true), followUp = true)
        turn.feed(event("task.status", parent = "u", status = "completed"))
        assertFalse(turn.complete())
        turn.feed(event("delta.message_done", "assistant-msg-detail", text = "answer"))
        assertEquals("initial\nanswer", turn.finalText)
        assertTrue(turn.complete())
        turn.expectFollowUp()
        turn.acknowledge(ChatReceipt("u3", "s", isThread = true), followUp = true)
        turn.feed(event("task.status", parent = "u", status = "completed"))
        assertFalse(turn.complete())
        turn.feed(event("task.status", status = "running", task = "new"))
        turn.feed(event("task.status", status = "completed", task = "new"))
        assertTrue(turn.complete())
    }

    @Test fun boundedHoldsAndEvictionAndDedicatedAck() {
        val turn = MuseTurn("s", ownsChat = true)
        assertThrows(IllegalArgumentException::class.java) { turn.acknowledge(ChatReceipt("u", "s")) }
        assertThrows(IllegalArgumentException::class.java) { turn.acknowledge(user.copy(sessionId = "elsewhere")) }
        repeat(64) { turn.feed(event("agent.status")) }
        assertThrows(IllegalArgumentException::class.java) { turn.feed(event("agent.status")) }
        assertThrows(IllegalArgumentException::class.java) {
            MuseTurn().feed(event("delta.text_append", "r", text = "あ".repeat(22000)))
        }
        val scope = ReplayScope(1)
        scope.retireRequest(ChatReceipt("oldest", "s"))
        scope.retireRequest(ChatReceipt("latest", "s"))
        val other = MuseTurn("s", ownsChat = true, replayScope = scope)
        other.acknowledge(user)
        other.feed(event("message.assistant", "oldest", text = "reused"))
        other.feed(event("message.assistant", "latest", text = "retired"))
        assertEquals("reused", other.finalText)
    }
}
