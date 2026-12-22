package jp.nuits.muse.protocol

/**
 * Notices a "busy" call on which nothing happens any more, e.g. because the server never settled a
 * turn. The clock runs from the last server activity, playback progress or idle moment, whichever
 * is latest. Not thread-safe; the caller holds its own lock.
 */
internal class StaleBusyGuard(private val timeoutMs: Long = STALE_BUSY_TIMEOUT_MS) {
    companion object {
        const val STALE_BUSY_TIMEOUT_MS = 25_000L
    }

    private var lastActivityMs: Long? = null

    fun activity(nowMs: Long) {
        lastActivityMs = nowMs
    }

    /** True once per stale period: the clock restarts when this reports it. */
    fun expired(busy: Boolean, playing: Boolean, nowMs: Long): Boolean {
        val last = lastActivityMs
        if (!busy || playing || last == null) {
            lastActivityMs = nowMs
            return false
        }
        if (nowMs - last < timeoutMs) return false
        lastActivityMs = nowMs
        return true
    }
}
