package jp.nuits.muse.protocol

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/** Feeds server events into a call and steps its watchdog on a fake clock. */
class StaleBusyCallTest {
    private class FakeSink : VoicePcmSink {
        var queued = 0
        var flushes = 0
        override val queueCapacityBytes = 48_000
        override val queuedBytes get() = queued
        override fun writePcm(pcm: ByteArray): Int {
            queued += pcm.size
            return queued
        }
        override fun flushPcm(): Int = queued.also {
            queued = 0
            flushes += 1
        }
    }

    private var now = 1_000L
    private val sink = FakeSink()
    private val events = mutableListOf<VoiceCallEvent>()
    private val silenceTimer = CallSilenceTimer { }
    private val call = RealtimeVoiceCall(
        session = LinkSession(
            noiseHost = "localhost",
            vmId = "vm",
            vmAuthToken = "token",
            device = DeviceDescription(nodeId = "node", displayName = "test", version = "0", guide = "test"),
        ),
        deviceId = "node",
        silenceTimer = silenceTimer,
        nowMs = { now },
        onEvent = { events.add(it) },
    )

    @Before fun ready() {
        call.sinkRef = sink
        feed("hatch.voice.session") { put("call_id", call.callId).put("session_id", "session") }
    }

    private fun feed(type: String, fill: JSONObject.() -> Unit = {}) = runBlocking {
        call.handleNdjsonEvent(JSONObject().put("type", type).apply(fill))
    }

    private fun turnStarted() = feed("hatch.voice.turn_started") {
        put("submission_message_id", "message").put("item_id", "item")
    }

    private fun audio(amplitude: Int) = feed("response.output_audio.delta") {
        val pcm = ByteBuffer.allocate(RealtimeVoiceCall.FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        while (pcm.hasRemaining()) pcm.putShort(amplitude.toShort())
        put("delta", Base64.getEncoder().encodeToString(pcm.array()))
    }

    /** Steps the watchdog every 100 ms; returns how long the call lasted and why it ended, if it did. */
    private fun run(forMs: Long, onStep: (elapsedMs: Long) -> Unit = {}): Pair<Long, String>? {
        val start = now
        while (now - start < forMs) {
            now += 100
            onStep(now - start)
            call.watchdogTick(1_000L)?.let { return (now - start) to it }
        }
        return null
    }

    private fun assertEndsAround(expectedMs: Long, reason: String, end: Pair<Long, String>?) {
        assertEquals(reason, end?.second)
        assertTrue("ended after ${end?.first} ms", end!!.first in expectedMs..expectedMs + 300)
    }

    @Test fun settledTurnEndsFiveSecondsLaterAsPlainSilence() {
        turnStarted()
        assertNull(run(10_000))
        feed("hatch.voice.turn_settled") { put("response_message_id", "message") }
        assertEndsAround(5_000, RealtimeVoiceCall.END_IDLE, run(60_000))
    }

    @Test fun turnThatNeverSettlesIsReleasedAfterTwentyFiveSeconds() {
        turnStarted()
        assertNull(run(24_900))
        assertEquals(listOf(VoiceCallEvent.WorkingChanged(true)), events.filterIsInstance<VoiceCallEvent.WorkingChanged>())
        assertEndsAround(5_100, RealtimeVoiceCall.END_STALE_BUSY, run(60_000))
        assertEquals(VoiceCallEvent.WorkingChanged(false), events.last())
    }

    @Test fun mismatchedSettlementIsReleasedToo() {
        turnStarted()
        feed("hatch.voice.turn_settled") { put("response_message_id", "another") }
        assertEndsAround(30_000, RealtimeVoiceCall.END_STALE_BUSY, run(60_000))
    }

    @Test fun responseThatNeverFinishesIsReleased() {
        feed("response.created") { put("response", JSONObject().put("id", "response")) }
        assertEndsAround(30_000, RealtimeVoiceCall.END_STALE_BUSY, run(60_000))
    }

    @Test fun heldInputIsReleased() {
        feed("hatch.voice.switch_input_hold") { put("held", true) }
        assertEndsAround(30_000, RealtimeVoiceCall.END_STALE_BUSY, run(60_000))
    }

    @Test fun repeatedHoldAndSilentAudioAreNotActivity() {
        turnStarted()
        feed("hatch.voice.switch_input_hold") { put("held", true) }
        val end = run(60_000) { elapsed ->
            if (elapsed % 1_000 == 0L) {
                feed("hatch.voice.switch_input_hold") { put("held", true) }
                audio(0)
            }
        }
        assertEndsAround(30_000, RealtimeVoiceCall.END_STALE_BUSY, end)
    }

    @Test fun serverEventsKeepALongToolCallOpen() {
        turnStarted()
        val end = run(120_000) { elapsed ->
            if (elapsed % 20_000 == 0L) feed("conversation.item.added") { put("item", JSONObject()) }
        }
        assertNull(end)
    }

    @Test fun audibleAudioFromTheServerKeepsTheCallOpen() {
        turnStarted()
        assertNull(run(120_000) { elapsed -> if (elapsed % 20_000 == 0L) audio(3_000) })
    }

    @Test fun movingPlaybackKeepsTheCallOpen() {
        turnStarted()
        sink.queued = 40_000
        assertNull(run(120_000) { sink.queued = if (sink.queued > 4_800) sink.queued - 4_800 else 40_000 })
        assertEquals(0, sink.flushes)
    }

    @Test fun playbackThatStoppedMovingIsFlushed() {
        sink.queued = 9_600
        assertEndsAround(30_000, RealtimeVoiceCall.END_STALE_BUSY, run(60_000))
        assertEquals(1, sink.flushes)
        assertTrue(VoiceCallEvent.PlaybackFlushed in events)
    }

    @Test fun lateReplyAfterRecoveryResumesTheCall() {
        turnStarted()
        assertNull(run(27_000))
        feed("response.created") { put("response", JSONObject().put("id", "late")) }
        assertNull(run(10_000))
        feed("response.done") { put("response", JSONObject().put("id", "late")) }
        assertEndsAround(5_000, RealtimeVoiceCall.END_IDLE, run(60_000))
    }

    @Test fun overallLimitStillApplies() {
        turnStarted()
        val end = run(400_000) { elapsed -> if (elapsed % 10_000 == 0L) turnStarted() }
        assertEquals(300_000L to RealtimeVoiceCall.END_OVERALL, end)
    }
}
