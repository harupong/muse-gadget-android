package jp.nuits.muse.audio

import org.junit.Assert.*
import org.junit.Test

class SoundPlayTest {
    @Test fun onlyVmPathsAndNoQueryInjection() {
        assertEquals("/fs/raw/work/a%20b%3F%23%25%E9%9F%B3.mp3", soundPath("/work/a b?#%音.mp3"))
        for (path in listOf("/", "", "../a", "/x/../y", "x\\..\\y", "x\n", "音".repeat(86))) {
            assertThrows(IllegalArgumentException::class.java) { soundPath(path) }
        }
    }
}
