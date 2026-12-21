package jp.nuits.muse.protocol

import jp.nuits.muse.rtc.RealtimeVideoCall
import jp.nuits.muse.rtc.VideoCallEvent
import jp.nuits.muse.rtc.VideoH264Sink
import kotlinx.coroutines.*

/** The peer admits a synthetic call and performs ICE over real loopback sockets. */
internal suspend fun LinkSession.exerciseVideo() {
    for (reason in listOf("user_hangup", "cancel", "remote_end", "idle_timeout", "ice_cancel")) {
        val connected = CompletableDeferred<String>()
        val timer = CallSilenceTimer {}
        if (reason == "idle_timeout") timer.expired(false, 0L)
        val video = object : VideoH264Sink {
            override val needsKeyframe = false
            override fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?) = Unit
        }
        val call = RealtimeVideoCall(this, device.nodeId, video, silenceTimer = timer,
            onEvent = { if (it is VideoCallEvent.Connected) connected.complete(it.transport) },
            onRemoteCleanupFailed = { _, _ -> error("end-call not acknowledged") })
        val source = object : VoicePcmSource {
            override suspend fun nextFrame(): ByteArray? = awaitCancellation()
        }
        var flushes = 0
        val sink = object : VoicePcmSink {
            override val queueCapacityBytes = 8192
            override val queuedBytes = 0
            override fun writePcm(pcm: ByteArray) = 0
            override fun flushPcm(): Int { flushes++; return 0 }
        }
        withTimeout(3_000) {
            val job = async { call.run(source, sink) }
            if (reason == "ice_cancel") {
                while (request("GET", "/test/ice-state").first == 202) delay(20)
                check(!connected.isCompleted)
                call.requestHangup(reason)
                check(job.await() == reason && flushes == 1)
                return@withTimeout
            }
            val path = connected.await()
            check(path == if (reason == "user_hangup" || reason == "cancel") "tcp4" else "udp4")
            when (reason) {
                "user_hangup" -> call.requestHangup()
                "cancel" -> job.cancelAndJoin()
            }
            if (reason != "cancel") {
                val actual = job.await()
                check(actual == reason) { "Expected $reason but got $actual ($path)" }
            }
            check(flushes == 1)
        }
    }
}
