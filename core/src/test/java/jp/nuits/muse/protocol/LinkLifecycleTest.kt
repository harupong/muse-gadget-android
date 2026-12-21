package jp.nuits.muse.protocol

import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class LinkLifecycleTest {
    private class Socket : WebSocket {
        var sends = 0
        var onSend: (Int) -> Unit = {}
        var rejectAt = Int.MAX_VALUE
        var throws = false
        var aborted = false
        var resetError = false
        override fun request() = Request.Builder().url("https://localhost/").build()
        override fun queueSize() = 0L
        override fun send(text: String) = error("binary only")
        override fun send(bytes: ByteString): Boolean {
            onSend(++sends)
            if (sends != rejectAt) return true
            if (resetError) error("reset failed")
            if (throws) throw IOException("synthetic send failure")
            return false
        }
        override fun close(code: Int, reason: String?) = true
        override fun cancel() { aborted = true }
    }

    private fun session(socket: Socket? = null): LinkSession {
        val link = LinkSession("localhost", "vm", "synthetic",
            DeviceDescription("gadget-112233", "Test", "1", guide = "Test"),
            ownerGuard = { socket != null }, httpClient = OkHttpClient())
        if (socket != null) {
            // Install an already-handshaken transport to fail a precise frame of an otherwise valid batch.
            fun set(name: String, value: Any) = LinkSession::class.java.getDeclaredField(name).apply {
                isAccessible = true
                set(link, value)
            }
            fun cipher() = NoiseXX.CipherState().apply { initializeKey(ByteArray(32)) }
            set("ws", socket)
            set("transport", NoiseTransport(cipher(), cipher()))
        }
        return link
    }

    @Test fun failedEncryptedBatchAbortsAllRequestsAndRejectsFurtherSends() = runBlocking {
        for (throwError in listOf(true, false)) {
            val socket = Socket().apply { throws = throwError }
            val link = session(socket)
            val stream = link.openStreamRequest("POST", "/stream")
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { link.request("GET", "/pending") }.exceptionOrNull()
            }
            socket.rejectAt = socket.sends + 2
            val failure = runCatching {
                if (throwError) stream.sendBody(ByteArray(65536))
                else link.request("POST", "/large", ByteArray(130000), timeoutMs = 300)
            }.exceptionOrNull()
            try {
                assertTrue(failure is IOException)
                assertTrue(socket.aborted)
                assertTrue(withTimeout(500) { pending.await() } is IOException)
                assertTrue(runCatching { withTimeout(500) { stream.waitResponse() } }.exceptionOrNull() is IOException)
                assertTrue(runCatching { link.openStreamRequest("GET", "/again") }.isFailure)
                assertEquals(socket.rejectAt, socket.sends)
            } finally {
                pending.cancelAndJoin()
            }
        }
    }

    @Test fun preEncryptionRejectionDoesNotBreakSessionAndCloseResumesWaiter() = runBlocking {
        val socket = Socket()
        val stream = session(socket).openStreamRequest("POST", "/stream")
        val pending = async(start = CoroutineStart.UNDISPATCHED) { runCatching { stream.waitResponse() }.exceptionOrNull() }
        assertTrue(runCatching { stream.sendBody(byteArrayOf(1)) { error("stale frame") } }.isFailure)
        stream.sendBody(byteArrayOf(2))
        stream.close()
        stream.close()
        assertEquals(3, socket.sends)
        assertFalse(socket.aborted)
        try {
            assertTrue(withTimeout(500) { pending.await() } is IOException)
        } finally { pending.cancelAndJoin() }
    }

    @Test fun waitsOnTheSameChatQueueWithinTheirDeadlineAndOtherChatsRemainIndependent() = runBlocking {
        val socket = Socket()
        val link = session(socket)
        val first = launch(start = CoroutineStart.UNDISPATCHED) { link.chat("first") }
        val other = launch(start = CoroutineStart.UNDISPATCHED) { link.chat("other", "side") }
        try {
            assertEquals(4, socket.sends) // Two subscriptions, each with its own body.
            val expired = runCatching { link.chat("expired", timeoutMs = 40) }.exceptionOrNull()
            assertTrue(expired is TimeoutCancellationException)
            assertEquals(4, socket.sends)
            val queued = launch(start = CoroutineStart.UNDISPATCHED) { link.chat("next") }
            try {
                assertEquals(4, socket.sends)
                first.cancelAndJoin()
                yield()
                assertEquals(7, socket.sends) // Reset the first stream, then open the next one.
            } finally { queued.cancelAndJoin() }
        } finally {
            first.cancelAndJoin()
            other.cancelAndJoin()
        }
        assertFalse(socket.aborted)
    }

    @Test fun timedOutOrCancelledRequestResetsOnlyItsStream() = runBlocking {
        val socket = Socket()
        val link = session(socket)
        assertTrue(runCatching { link.request("GET", "/timeout", timeoutMs = 10) }
            .exceptionOrNull() is TimeoutCancellationException)
        assertEquals(2, socket.sends)
        launch(start = CoroutineStart.UNDISPATCHED) { link.request("GET", "/cancel") }.cancelAndJoin()
        assertEquals(4, socket.sends)
        assertFalse(socket.aborted)
    }

    @Test fun cancellationDuringAnUploadSendsOnlyTheStartedChunkAndReset() = runBlocking {
        val socket = Socket()
        val link = session(socket)
        val uploading = launch(start = CoroutineStart.LAZY) {
            link.request("POST", "/upload", ByteArray(150_000))
        }
        socket.onSend = { if (it == 2) uploading.cancel() }
        uploading.start()
        uploading.join()
        assertTrue(uploading.isCancelled)
        assertEquals(3, socket.sends) // Request head, first body chunk, reset.
        link.openStreamRequest("GET", "/after").close()
        assertEquals(5, socket.sends)
        assertFalse(socket.aborted)
    }

    @Test fun resetFailureTearsDownTransportWithoutMaskingTheTimeout() = runBlocking {
        val socket = Socket().apply { rejectAt = 2; resetError = true }
        val error = runCatching { session(socket).request("GET", "/timeout", timeoutMs = 10) }.exceptionOrNull()
        assertTrue(socket.aborted)
        assertTrue(error is TimeoutCancellationException)
    }

    @Test fun completedSessionCannotRunAgain() = runBlocking {
        val link = session()
        assertEquals(LinkOutcome.CLOSED, link.run(CompletableDeferred()))
        assertTrue(runCatching { link.run(CompletableDeferred()) }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun controlDecoderPreservesCompleteMessagesBeforeFramingError() {
        val decoder = ControlFraming.Decoder()
        val before = ControlFraming.encodeMessage(JSONObject().put("event", "link.unpaired"))
        val oversized = byteArrayOf(1, 0, 64, 0)
        assertTrue(decoder.feed(before.copyOf(3)).isEmpty())
        val messages = decoder.feed(before.copyOfRange(3, before.size) + oversized)
        assertEquals("link.unpaired", messages.single().getString("event"))
        assertThrows(IllegalArgumentException::class.java) { decoder.feed(byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { ControlFraming.Decoder().feed(oversized) }
    }
}
