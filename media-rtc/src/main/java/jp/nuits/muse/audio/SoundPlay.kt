package jp.nuits.muse.audio

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import jp.nuits.muse.protocol.Command
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.NoiseHeader
import jp.nuits.muse.protocol.Parameter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private const val MAX_SOUND_BYTES = 512 * 1024
private const val MAX_DURATION_MS = 30_000

internal fun soundPath(path: String): String {
    val file = path.trimStart('/')
    require(file.isNotEmpty() && path.toByteArray().size <= 255 && ".." !in file.split('/'))
    require(path.none { it.code < 32 || it.code == 127 || it == '\\' })
    return buildString {
        append("/fs/raw/")
        for (byte in file.toByteArray()) {
            val c = byte.toInt().toChar()
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-._~/") append(c)
            else append("%%%02X".format(byte.toInt() and 255))
        }
    }
}

fun interface SoundPlayer {
    /** Start an in-memory clip and return its full duration in milliseconds. Stop at limitMs. */
    suspend fun play(mp3: ByteArray, limitMs: Int): Int
}

class AndroidSoundPlayer : SoundPlayer, Closeable {
    private val main = Handler(Looper.getMainLooper())
    private var active: MediaPlayer? = null

    private class Clip(private val bytes: ByteArray) : MediaDataSource() {
        override fun getSize() = bytes.size.toLong()
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position !in 0 until getSize()) return -1
            val start = position.toInt()
            val length = minOf(size, bytes.size - start)
            bytes.copyInto(buffer, offset, start, start + length)
            return length
        }
        override fun close() = Unit
    }

    override suspend fun play(mp3: ByteArray, limitMs: Int): Int {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(Clip(mp3))
            require(extractor.trackCount == 1)
            val format = extractor.getTrackFormat(0)
            require(format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_MPEG)
            require(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) >= 11_000)
        } finally {
            extractor.release()
        }
        return withContext(Dispatchers.Main.immediate) {
            check(active == null) { "sound already playing" }
            val player = MediaPlayer()
            active = player
            try {
                player.setDataSource(Clip(mp3))
                player.setOnCompletionListener { release(it) }
                val prepared = CompletableDeferred<Unit>()
                player.setOnErrorListener { p, _, _ ->
                    prepared.completeExceptionally(java.io.IOException("MP3 playback failed"))
                    release(p)
                    true
                }
                player.setOnPreparedListener { prepared.complete(Unit) }
                player.prepareAsync()
                prepared.await()
                val duration = player.duration
                require(duration > 0)
                player.start()
                main.postDelayed({ release(player) }, player, limitMs.toLong())
                duration
            } catch (e: Exception) {
                release(player)
                throw e
            }
        }
    }

    private fun release(player: MediaPlayer) {
        if (active !== player) return
        main.removeCallbacksAndMessages(player)
        active = null
        player.release()
    }

    override fun close() {
        if (Looper.myLooper() == main.looper) active?.let(::release)
        else main.post { active?.let(::release) }
    }
}

fun LinkSession.soundPlayCommand(player: SoundPlayer): Command {
    val busy = AtomicBoolean()
    return Command("sound.play", "Play an MP3 from this VM, up to 512 KiB and 30 seconds.",
        timeoutMs = 55_000,
        required = mapOf("path" to Parameter(JsonType.STRING, "MP3 path on the VM, e.g. workspace/chime.mp3")),
    ) { args ->
        check(busy.compareAndSet(false, true))
        try {
            val path = soundPath(args.getString("path"))
            val stream = openStreamRequest("GET", path, listOf(
                NoiseHeader("x-request-id", UUID.randomUUID().toString()),
                NoiseHeader("x-app-id", "musegadget"),
                NoiseHeader("Accept", "audio/mpeg"),
                NoiseHeader("Range", "bytes=0-${MAX_SOUND_BYTES - 1}"),
            ), maxBufferBytes = MAX_SOUND_BYTES)
            val bytes = try {
                stream.halfClose()
                val status = stream.waitResponse()
                require(status == 200 || status == 206)
                val data = ByteArrayOutputStream()
                while (true) {
                    val chunk = stream.readChunk() ?: break
                    require(data.size() + chunk.size <= MAX_SOUND_BYTES)
                    data.write(chunk)
                }
                require(data.size() > 0)
                if (status == 206) {
                    val range = stream.responseHeaders.singleOrNull { it.key.equals("Content-Range", true) }
                    require(range?.value == "bytes 0-${data.size() - 1}/${data.size()}") { "Incomplete MP3" }
                }
                data.toByteArray()
            } finally {
                withContext(NonCancellable) { stream.close() }
            }
            check(isOwned() && isReadyAndOpen)
            val duration = player.play(bytes, MAX_DURATION_MS)
            JSONObject().put("queued", true).put("bytes", bytes.size)
                .put("duration_ms", minOf(duration, MAX_DURATION_MS)).put("truncated", duration > MAX_DURATION_MS)
        } finally {
            busy.set(false)
        }
    }
}
