package jp.nuits.muse.protocol

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class CrashReportsTest {
    @get:Rule val temp = TemporaryFolder()
    private val pairing = SavedPairing("access", "refresh", "device", "user", "", "", "", 0, "", "gadget-123456")

    @Test fun crashIsRedactedAndClearsOnlyAfterSuccessfulSend() = runBlocking {
        val dir = temp.newFolder()
        val store = GadgetStateStore(dir)
        store.saveNewPairing(pairing)
        try {
            store.crashReports.trackService { error("private detail") }
        } catch (_: IllegalStateException) {}
        assertFalse(dir.resolve("error_report.json").readText().contains("private detail"))
        val reports = GadgetStateStore(dir).crashReports
        try {
            reports.sendPending { throw IOException() }
        } catch (_: IOException) {}
        reports.recordCrash()
        var calls = 0
        reports.sendPending {
            calls++
            assertEquals("link.error_report", it.getString("method"))
            assertEquals(2, it.getJSONObject("report").getInt("consecutive_count"))
            assertTrue(it.toString().toByteArray().size < 512)
            reports.recordCrash()
        }
        reports.sendPending { calls++; assertEquals(3, it.getJSONObject("report").getInt("consecutive_count")) }
        reports.sendPending { fail() }
        assertEquals(2, calls)
        reports.recordNormalExit()
        reports.recordCrash()
        reports.sendPending { assertEquals(1, it.getJSONObject("report").getInt("consecutive_count")) }
    }

    @Test fun unpairAndReplacementClearPendingCrash() = runBlocking {
        val store = GadgetStateStore(temp.newFolder())
        store.saveNewPairing(pairing)
        store.crashReports.recordCrash()
        store.saveNewPairing(pairing)
        store.crashReports.sendPending { fail() }
        store.crashReports.recordCrash()
        store.unpair()
        store.crashReports.sendPending { fail() }
    }
}
