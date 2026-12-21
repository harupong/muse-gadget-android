package jp.nuits.muse.ble

import org.junit.Assert.*
import org.junit.Test

class PairingNameTest {
    @Test fun emptyMatchingAndRejectedNamesDoNotPreventPairingOrNeedRestoration() {
        for (name in listOf(null, "", "  ", "MuseGadget123456")) {
            assertNull(PairingName.change(name, "MuseGadget123456") { error("must not rename") })
        }
        assertNull(PairingName.change("Desk", "MuseGadget123456") { false })
        assertNull(PairingName.change("Desk", "MuseGadget123456") { throw SecurityException() })
    }

    @Test fun restoresOnlyAcceptedChangeAndPreservesUserEdits() {
        val writes = mutableListOf<String>()
        val saved = PairingName.change("机", "MuseGadget123456") { writes.add(it) }!!
        assertTrue(saved.restore("MuseGadget123456") { writes.add(it) })
        assertTrue(saved.restore("別の名前") { error("must not undo user rename") })
        assertEquals(listOf("MuseGadget123456", "机"), writes)
        assertFalse(saved.restore("MuseGadget123456") { false })
    }
}
