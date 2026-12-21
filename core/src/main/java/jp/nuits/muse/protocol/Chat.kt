package jp.nuits.muse.protocol

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID

private fun headers(vararg extra: NoiseHeader) = listOf(
    NoiseHeader("x-request-id", UUID.randomUUID().toString()),
    NoiseHeader("x-app-id", "musegadget"), *extra,
)
private val json = NoiseHeader("Content-Type", "application/json")
private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

private fun Pair<Int, ByteArray>.result(): JSONObject {
    if (first !in 200..299) throw IOException("Chat request refused: HTTP $first")
    val body = JSONObject(second.decodeToString())
    if (body.opt("ok") == false || !body.isNull("error")) throw IOException("Chat request rejected")
    return if (body.has("result")) body.getJSONObject("result") else body
}

suspend fun LinkSession.sendChat(message: String, sessionId: String? = null, voice: Boolean = false): ChatReceipt {
    val body = JSONObject().put("message", message).put("device_id", device.nodeId)
        .put("session_id", sessionId).put("output_modality", if (voice) "voice" else "text")
    val ack = request("POST", "/chat/stream", body.toString().toByteArray(), headers(json)).result()
    val session = ack.string("session_id")
    if (sessionId != null && (sessionId != session || ack.opt("is_thread") != true))
        throw IOException("Side chat acknowledgement mismatch")
    val id = ack.string("message_id") ?: ack.string("reply_to_message_id")
    if (id.isNullOrBlank() || id.length > 512) throw IOException("Invalid chat acknowledgement")
    return ChatReceipt(id, session)
}

suspend fun LinkSession.chatHistory(receipt: ChatReceipt): MuseTurn? {
    val session = requireNotNull(receipt.sessionId)
    val path = "/chat/history?session_id=${encode(session)}&limit=100"
    val events = request("GET", path, headers = headers()).result().getJSONArray("chat_events")
    return MuseTurn.fromHistory(events, receipt, device.nodeId)
}

internal class ChatEvents {
    private val pending = ByteArrayOutputStream()

    fun feed(bytes: ByteArray, accept: (JSONObject) -> Unit) {
        var start = 0
        for (i in 0..bytes.size) {
            if (i != bytes.size && bytes[i] != 10.toByte()) continue
            require(pending.size() + i - start <= 256 * 1024) { "Chat event exceeds 256 KiB" }
            pending.write(bytes, start, i - start)
            if (i < bytes.size) finish(accept)
            start = i + 1
        }
    }

    fun finish(accept: (JSONObject) -> Unit) {
        if (pending.size() == 0) return
        val line = pending.toByteArray()
        pending.reset()
        val event = try {
            JSONObject(line.decodeToString(throwOnInvalidSequence = true))
        } catch (_: JSONException) {
            return
        } catch (_: java.nio.charset.CharacterCodingException) {
            return
        }
        if (event.string("type") == "event") accept(event)
    }
}

/** Subscribe before posting. The stream buffers events arriving before the receipt. */
suspend fun LinkSession.chat(
    message: String,
    sessionId: String? = null,
    voice: Boolean = false,
    timeoutMs: Long = 120_000,
): List<ChatReply> = withTimeout(timeoutMs) {
    val stream = openStreamRequest("POST", "/chat/subscribe", headers(json, NoiseHeader("Accept", "application/x-ndjson")),
        maxBufferBytes = 1024 * 1024)
    try {
        stream.sendBody(JSONObject().put("session_id", sessionId).toString().toByteArray(), endBody = true)
        stream.waitResponse()
        val receipt = sendChat(message, sessionId, voice)
        val turn = MuseTurn(receipt)
        val parser = ChatEvents()
        while (true) {
            val remaining = turn.remainingMs()
            if (remaining <= 0) break
            val chunk = withTimeoutOrNull(remaining) { stream.readChunk() ?: ByteArray(0) } ?: break
            if (chunk.isEmpty()) {
                parser.finish(turn::feed)
                if (turn.finalText == null) throw IOException("Chat subscription ended before reply")
                break
            }
            parser.feed(chunk, turn::feed)
        }
        val completed = if (sessionId == null) turn else {
            var history = chatHistory(receipt)
            val expected = turn.replies.filter { it.bound && caption(it.text).isNotBlank() }
                .map { it.messageId.removePrefix("assistant-msg-") }.toSet()
            while (history == null || history.finalText.isNullOrBlank() || !history.replies
                    .map { it.messageId.removePrefix("assistant-msg-") }.containsAll(expected)) {
                kotlinx.coroutines.delay(500)
                history = chatHistory(receipt)
            }
            history
        }
        val replies = completed.replies.filter { it.bound }.map { it.copy(text = caption(it.text)) }.filter { it.text.isNotBlank() }
        if (replies.isEmpty()) throw IOException("No visible reply")
        replies
    } finally {
        withContext(NonCancellable) { stream.close() }
    }
}

/** MP3 chunks for a voice-modality reply. The caller owns playback. */
suspend fun LinkSession.streamTts(messageId: String, consume: suspend (ByteArray) -> Unit) {
    require(messageId.isNotBlank())
    val stream = openStreamRequest("GET", "/api/voice/tts-stream?message_id=${encode(messageId)}",
        headers(NoiseHeader("Accept", "audio/mpeg")), maxBufferBytes = 8 * 1024 * 1024)
    try {
        stream.halfClose()
        withTimeout(30_000) { stream.waitResponse() }
        while (true) consume(withTimeout(30_000) { stream.readChunk() } ?: break)
    } finally {
        withContext(NonCancellable) { stream.close() }
    }
}
