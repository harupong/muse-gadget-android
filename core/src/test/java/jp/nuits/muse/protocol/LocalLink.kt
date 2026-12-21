package jp.nuits.muse.protocol

import jp.nuits.muse.audio.SoundPlayer
import jp.nuits.muse.audio.soundPlayCommand
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.file.Files

/** Runs only against the Python peer bound to loopback by verify_interop.py. */
internal fun exerciseLink(port: Int): JSONObject = runBlocking {
    val dir = Files.createTempDirectory("muse-link-test").toFile()
    val client = OkHttpClient()
    val store = GadgetStateStore(dir)
    store.saveNewPairing(SavedPairing("access", "refresh", "device", "", "", "", "", 0, "", "gadget-123456"))
    store.crashReports.recordCrash()
    val stop = CompletableDeferred<Unit>()
    val link = LinkSession("localhost", "vm", "synthetic",
        DeviceDescription("gadget-123456", "Desk", "1", guide = "Guide", capabilities = JSONObject().put("audio", true)),
        commands = {
            listOf(Command("test.echo", "Echo", mapOf("text" to Parameter(JsonType.STRING, "text"))) { it },
                soundPlayCommand(object : SoundPlayer {
                    override var state = SoundPlayer.State.IDLE
                    override suspend fun play(mp3: ByteArray, limitMs: Int): Int {
                        check(mp3.contentEquals("test audio".toByteArray()) && limitMs == 30_000)
                        state = SoundPlayer.State.BUSY
                        return 42
                    }
                }))
        },
        crashReports = store.crashReports,
        httpClient = client,
        noiseUrlOverride = "ws://127.0.0.1:$port/v1/noise",
    )
    val connection = async(Dispatchers.IO) { link.run(stop) }
    try {
        withTimeout(45_000) {
            link.waitRegistered()
            val reply = link.chat("Hello", "thread", voice = true).single()
            val audio = ByteArrayOutputStream()
            link.streamTts(reply.messageId) { audio.write(it) }
            link.exerciseAvatar(dir)
            link.exerciseChat()
            link.exerciseVideo()
            store.crashReports.sendPending { error("report was not cleared") }
            val timeout = runCatching { link.request("GET", "/timeout", timeoutMs = 200) }.exceptionOrNull()
            check(timeout is TimeoutCancellationException)
            val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { link.request("GET", "/cancelled") }
            cancelled.cancelAndJoin()
            check(link.request("GET", "/unpair").first == 200)
            check(connection.await() == LinkOutcome.UNPAIRED)
            JSONObject().put("reply", reply.text).put("tts", audio.toString("UTF-8"))
        }
    } finally {
        stop.complete(Unit)
        connection.await()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        dir.deleteRecursively()
    }
}
