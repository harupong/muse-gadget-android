package jp.nuits.muse.protocol

/**
 * One timer per call. Only the watchdog publishes countdown changes.
 *
 * @param replyMs how long to wait after speech or a reply that is not a question. Pass [VIDEO_REPLY_MS]
 * for a video call.
 */
class CallSilenceTimer(
    private val replyMs: Long,
    private val onCountdown: (Int) -> Unit,
) {
    constructor(onCountdown: (Int) -> Unit) : this(REPLY_MS, onCountdown)

    companion object {
        /** Nothing said since the call opened. */
        const val INITIAL_MS = 7_000L
        const val REPLY_MS = 5_000L
        const val QUESTION_MS = 10_000L
        const val COUNTDOWN_MS = 3_000L

        /** Video calls cannot tell that the Muse is still working, so silence has to cover that too. */
        const val VIDEO_REPLY_MS = 15_000L
    }

    private var timeoutMs = INITIAL_MS
    private var conversationStarted = false
    private var sinceMs: Long? = null
    private var displayed = 0

    @Synchronized
    fun speech() {
        restart(replyMs)
    }

    @Synchronized
    fun reply(text: String) {
        val end = text.trimEnd { it.isWhitespace() || it in "。.!！…」』）”" }
        val question = end.endsWith('?') || end.endsWith('？') || end.endsWith("ですか") ||
            end.endsWith("ますか") || end.endsWith("しょうか")
        restart(if (question) QUESTION_MS else replyMs)
    }

    private fun restart(timeout: Long) {
        conversationStarted = true
        timeoutMs = timeout
        sinceMs = null
    }

    @Synchronized
    fun expired(busy: Boolean, nowMs: Long = System.nanoTime() / 1_000_000): Boolean {
        if (busy) {
            sinceMs = null
            if (!conversationStarted) restart(replyMs)
        } else if (sinceMs == null) {
            sinceMs = nowMs
        }
        val remaining = timeoutMs - (nowMs - (sinceMs ?: nowMs))
        val seconds = if (remaining in 1..COUNTDOWN_MS) ((remaining + 999) / 1000).toInt() else 0
        if (seconds != displayed && remaining > 0) {
            displayed = seconds
            onCountdown(seconds)
        }
        return remaining <= 0
    }
}
