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
                soundPlayCommand(SoundPlayer { bytes, limit ->
                    check(bytes.contentEquals("test audio".toByteArray()) && limit == 30_000)
                    42
                }))
        },
        crashReports = store.crashReports,
        httpClient = client,
        noiseUrlOverride = "ws://127.0.0.1:$port/v1/noise",
    )
    val connection = async(Dispatchers.IO) { link.run(stop) }
    try {
        withTimeout(15_000) {
            link.waitRegistered()
            val reply = link.chat("Hello", "thread", voice = true).single()
            val audio = ByteArrayOutputStream()
            link.streamTts(reply.messageId) { audio.write(it) }
            store.crashReports.sendPending { error("report was not cleared") }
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
