package jp.nuits.muse.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallSilenceTimerTest {
    private val shown = mutableListOf<Int>()
    private val timer = CallSilenceTimer { shown.add(it) }

    @Test fun noSpeechEndsAfterSevenSeconds() {
        for (second in 0..6) assertFalse(timer.expired(false, second * 1000L))
        assertEquals(listOf(3, 2, 1), shown)
        assertTrue(timer.expired(false, 7000))
    }

    @Test fun replyWaitsFiveSecondsAndCountsDownTheLastThree() {
        timer.reply("おはようございます。")
        assertFalse(timer.expired(false, 0))
        assertFalse(timer.expired(false, 1_999))
        assertEquals(emptyList<Int>(), shown)
        for (ms in listOf(2_000L, 3_000L, 4_000L, 4_999L)) assertFalse(timer.expired(false, ms))
        assertEquals(listOf(3, 2, 1), shown)
        assertTrue(timer.expired(false, 5_000))
    }

    @Test fun userSpeechWaitsFiveSeconds() {
        timer.speech()
        assertFalse(timer.expired(false, 0))
        assertFalse(timer.expired(false, 4_999))
        assertTrue(timer.expired(false, 5_000))
    }

    @Test fun busyTimeDoesNotConsumeReplyWindow() {
        timer.reply("おはようございます。")
        assertFalse(timer.expired(true, 0))
        assertFalse(timer.expired(true, 60_000))
        assertFalse(timer.expired(false, 61_000))
        assertFalse(timer.expired(false, 65_999))
        assertTrue(timer.expired(false, 66_000))
    }

    @Test fun busyBeforeAnyWordsStartsTheReplyWindow() {
        assertFalse(timer.expired(true, 0))
        assertFalse(timer.expired(false, 1_000))
        assertFalse(timer.expired(false, 5_999))
        assertTrue(timer.expired(false, 6_000))
    }

    @Test fun questionWaitsTenSeconds() {
        for (text in listOf("どうですか？", "Ready? ", "始めましょうか。", "何時にしますか")) {
            timer.reply(text)
            assertFalse(timer.expired(false, 0))
            assertFalse(timer.expired(false, 9_999))
            assertTrue(timer.expired(false, 10_000))
        }
    }

    @Test fun speechAndNewReplyCancelCountdown() {
        timer.expired(false, 0)
        timer.expired(false, 6000)
        timer.speech()
        assertFalse(timer.expired(false, 7000))
        timer.expired(false, 9_000)
        assertFalse(timer.expired(true, 10_000))
        assertEquals(listOf(1, 0, 3, 0), shown)
    }

    @Test fun videoCallKeepsItsLongerReplyWindow() {
        val video = CallSilenceTimer(replyMs = CallSilenceTimer.VIDEO_REPLY_MS) { shown.add(it) }
        video.speech()
        assertFalse(video.expired(false, 0))
        assertFalse(video.expired(false, 14_999))
        assertTrue(video.expired(false, 15_000))
    }
}
