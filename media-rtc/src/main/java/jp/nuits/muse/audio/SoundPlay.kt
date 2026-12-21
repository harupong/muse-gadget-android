package jp.nuits.muse.audio

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import jp.nuits.muse.protocol.Command
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.NoiseHeader
import jp.nuits.muse.protocol.Parameter
import jp.nuits.muse.protocol.ResponseSizeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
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

interface SoundPlayer {
    enum class State { IDLE, BUSY, CLOSED }

    /** BUSY covers preparation and the entire playback, even after play() has returned. */
    val state: State
    suspend fun play(mp3: ByteArray, limitMs: Int): Int
}

private fun SoundPlayer.requireIdle() {
    when (state) {
        SoundPlayer.State.IDLE -> Unit
        SoundPlayer.State.BUSY -> throw CommandFailure("busy", "Wait until the current sound ends")
        SoundPlayer.State.CLOSED -> throw CommandFailure("unsupported", "The sound player is closed")
    }
}

class AndroidSoundPlayer : SoundPlayer, Closeable {
    private val main = Handler(Looper.getMainLooper())
    private class Playback(val player: MediaPlayer, val prepared: CompletableDeferred<Unit> = CompletableDeferred())
    @Volatile private var active: Playback? = null
    @Volatile private var closed = false

    override val state: SoundPlayer.State get() = when {
        closed -> SoundPlayer.State.CLOSED
        active != null -> SoundPlayer.State.BUSY
        else -> SoundPlayer.State.IDLE
    }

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
        requireIdle()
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
            requireIdle()
            val player = MediaPlayer()
            val playback = Playback(player)
            active = playback
            try {
                player.setDataSource(Clip(mp3))
                player.setOnCompletionListener { release(playback) }
                player.setOnErrorListener { _, _, _ ->
                    release(playback, CommandFailure("not_mp3", "MP3 playback failed"))
                    true
                }
                player.setOnPreparedListener { playback.prepared.complete(Unit) }
                player.prepareAsync()
                playback.prepared.await()
                synchronized(this@AndroidSoundPlayer) {
                    if (closed || active !== playback) throw CommandFailure("interrupted", "Sound was stopped")
                    val duration = player.duration
                    require(duration > 0)
                    player.start()
                    main.postDelayed({ release(playback) }, player, limitMs.toLong())
                    duration
                }
            } catch (e: Exception) {
                release(playback)
                throw e
            }
        }
    }

    private fun release(playback: Playback, error: CommandFailure? = null) {
        if (active !== playback) return
        main.removeCallbacksAndMessages(playback.player)
        active = null
        playback.player.release()
        if (!playback.prepared.isCompleted)
            playback.prepared.completeExceptionally(error ?: CommandFailure("interrupted", "Sound was stopped"))
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        if (Looper.myLooper() == main.looper) active?.let { release(it) }
        else main.post { active?.let { release(it) } }
    }
}

private fun tooLarge(): Nothing = throw CommandFailure("too_large", "The MP3 exceeds 512 KiB")

private suspend fun LinkSession.downloadSound(path: String): ByteArray {
    val stream = openStreamRequest("GET", path, listOf(
        NoiseHeader("x-request-id", UUID.randomUUID().toString()),
        NoiseHeader("x-app-id", "musegadget"),
        NoiseHeader("Accept", "audio/mpeg"),
        NoiseHeader("Range", "bytes=0-${MAX_SOUND_BYTES - 1}"),
    ), maxBufferBytes = MAX_SOUND_BYTES)
    try {
        stream.halfClose()
        val status = stream.awaitStatus()
        when (status) {
            404 -> throw CommandFailure("not_found", "Check the MP3 path on this VM")
            200, 206 -> Unit
            else -> throw CommandFailure("download_failed", "VM returned HTTP $status")
        }
        val range = stream.responseHeaders.singleOrNull { it.key.equals("Content-Range", true) }?.value
        val length = stream.responseHeaders.singleOrNull { it.key.equals("Content-Length", true) }?.value?.toLongOrNull()
        if ((length ?: 0) > MAX_SOUND_BYTES ||
            (status == 206 && (range?.substringAfter('/')?.toLongOrNull() ?: 0) > MAX_SOUND_BYTES)) tooLarge()
        val data = ByteArrayOutputStream()
        while (true) {
            val chunk = stream.readChunk() ?: break
            if (data.size() + chunk.size > MAX_SOUND_BYTES) tooLarge()
            data.write(chunk)
        }
        if (data.size() == 0) throw CommandFailure("empty", "The MP3 file is empty")
        if ((length != null && length != data.size().toLong()) ||
            (status == 206 && range != "bytes 0-${data.size() - 1}/${data.size()}"))
            throw CommandFailure("download_failed", "Incomplete MP3 download")
        return data.toByteArray()
    } finally {
        stream.close()
    }
}

fun LinkSession.soundPlayCommand(player: SoundPlayer): Command {
    val preparing = AtomicBoolean()
    return Command("sound.play", "Play an MP3 from this VM, up to 512 KiB and 30 seconds.",
        timeoutMs = 55_000,
        required = mapOf("path" to Parameter(JsonType.STRING, "MP3 path on the VM, e.g. workspace/chime.mp3")),
    ) { args ->
        if (!preparing.compareAndSet(false, true))
            throw CommandFailure("busy", "Another sound is being downloaded")
        try {
            player.requireIdle()
            val path = try {
                soundPath(args.getString("path"))
            } catch (_: IllegalArgumentException) {
                throw CommandFailure("bad_params", "Invalid MP3 path")
            }
            val bytes = try {
                downloadSound(path)
            } catch (_: ResponseSizeException) {
                tooLarge()
            } catch (_: IOException) {
                throw CommandFailure("download_failed", "Could not download the MP3")
            }
            if (!isOwned() || !isReadyAndOpen)
                throw CommandFailure("session_changed", "The connection changed before playback")
            val duration = try {
                player.play(bytes, MAX_DURATION_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CommandFailure) {
                throw e
            } catch (_: Exception) {
                throw CommandFailure("not_mp3", "Provide a decodable MP3 at 11 kHz or higher")
            }
            JSONObject().put("queued", true).put("bytes", bytes.size)
                .put("duration_ms", minOf(duration, MAX_DURATION_MS)).put("truncated", duration > MAX_DURATION_MS)
        } finally {
            preparing.set(false)
        }
    }
}
