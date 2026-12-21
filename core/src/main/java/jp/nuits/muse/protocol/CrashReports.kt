package jp.nuits.muse.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Opt-in reporting. No exception object, message, stack, device identifier or path is stored. */
class CrashReports internal constructor(private val store: GadgetStateStore) {
    private val file = File(store.dir, "error_report.json")
    private val sending = Mutex()

    fun recordCrash() = synchronized(store.lock) {
        if (store.loadPairing() == null) return@synchronized
        val count = store.readJson(file)?.optInt("count", 0) ?: 0
        store.writeAtomic(file, JSONObject().put("count", count + 1)
            .put("pending", count + 1).put("id", UUID.randomUUID().toString()).toString())
    }

    fun recordNormalExit() = synchronized(store.lock) {
        val state = store.readJson(file) ?: return@synchronized
        store.writeAtomic(file, state.put("count", 0).toString())
    }

    /** Wrap the application's long-lived service, not each connection attempt. */
    suspend fun <T> trackService(block: suspend () -> T): T {
        try {
            return block().also { runCatching { recordNormalExit() } }
        } catch (e: CancellationException) {
            runCatching { recordNormalExit() }
            throw e
        } catch (e: Exception) {
            runCatching { recordCrash() }
            throw e
        }
    }

    internal fun clear() { file.delete() }

    internal suspend fun sendPending(send: suspend (JSONObject) -> Unit) = sending.withLock {
        val state = synchronized(store.lock) { store.readJson(file) } ?: return@withLock
        val count = state.optInt("pending", 0)
        if (count <= 0) return@withLock
        val report = JSONObject().put("schema_version", 1).put("kind", "crash")
            .put("reason", "unhandled_exception").put("consecutive_count", count)
        send(JSONObject().put("method", "link.error_report").put("report", report))
        synchronized(store.lock) {
            val current = store.readJson(file)
            if (current != null && current.optString("id") == state.optString("id")) {
                current.remove("pending")
                store.writeAtomic(file, current.toString())
            }
        }
    }
}
