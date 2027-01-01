package dev.locus.core.llm

import dev.locus.core.model.AudioHold
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.sound
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.Base64
import java.util.UUID

/**
 * The sound of one request's recordings, kept out of its JSON (docs/design/audio-files.md, "Memory"). As text in the JSON, a
 * 14 MB file was 19 million characters, copied several times on its way out, which is more than a phone has to spare. Here
 * each recording is a short random mark in the JSON, and its base64 is written in the mark's place, a piece at a time,
 * while the body is sent. What the server gets is the same, byte for byte, and every attempt can send it again.
 */
class SoundParts private constructor(private val byMark: Map<String, ByteArray>) {

    /** [json] as the body to send, each mark replaced by its recording. */
    internal fun body(json: String): OutgoingContent = Body(pieces(json))

    /** [json] cut at the marks: its own text, and the recordings between. */
    private fun pieces(json: String): List<Piece> {
        val found = byMark.keys.map { it to json.indexOf(it) }.filter { it.second >= 0 }.sortedBy { it.second }
        var from = 0
        return buildList {
            for ((mark, at) in found) {
                add(Piece(json.substring(from, at).toByteArray(), sound = false))
                add(Piece(byMark.getValue(mark), sound = true))
                from = at + mark.length
            }
            add(Piece(json.substring(from).toByteArray(), sound = false))
        }
    }

    private class Piece(val bytes: ByteArray, val sound: Boolean) {
        /** Base64 writes three bytes as four characters, the last ones padded. */
        val length: Long get() = if (sound) (bytes.size + 2L) / RAW * ENCODED else bytes.size.toLong()
    }

    private class Body(private val pieces: List<Piece>) : OutgoingContent.WriteChannelContent() {
        override val contentLength: Long = pieces.sumOf { it.length }

        override suspend fun writeTo(channel: ByteWriteChannel) {
            val encoder = Base64.getEncoder()
            for (piece in pieces) {
                if (!piece.sound) {
                    channel.writeFully(piece.bytes)
                    continue
                }
                // Whole groups of three, so the pieces join into one base64 text.
                for (from in piece.bytes.indices step CHUNK) {
                    channel.writeFully(encoder.encode(piece.bytes.copyOfRange(from, minOf(from + CHUNK, piece.bytes.size))))
                }
            }
        }
    }

    companion object {
        private const val RAW = 3
        private const val ENCODED = 4
        private const val CHUNK = RAW * 16 * 1024
        private const val NAME = "recording:"
        private val NAMED = Regex("""(?:data:[\w.+-]+/[\w.+-]+;base64,)?$NAME(\d{1,18})""")

        /**
         * [request] with the sound of its recordings read through [reader] and marked. One that can't be read stays as it is, and
         * goes as a note; one that grew past the room since it was attached is held back.
         */
        internal fun of(request: ChatRequest, reader: AttachmentReader): ChatRequest {
            val byMark = mutableMapOf<String, ByteArray>()
            var room = AudioInput.MAX_BYTES
            val messages = request.messages.mapRecordings { a ->
                val bytes = readSound(a, reader)
                when {
                    bytes == null -> a
                    bytes.size > room -> a.copy(audio = a.audio?.copy(heldBack = AudioHold.SIZE))
                    else -> {
                        room -= bytes.size
                        val mark = "sound-" + UUID.randomUUID()
                        byMark[mark] = bytes
                        a.copy(audio = a.audio?.copy(mark = mark))
                    }
                }
            }
            return if (byMark.isEmpty()) request else request.copy(messages = messages, sounds = SoundParts(byMark))
        }

        /** [request] to look at, not to send: each recording is named by its size and never read ([namedSize]). */
        internal fun named(request: ChatRequest): ChatRequest =
            request.copy(messages = request.messages.mapRecordings { a -> a.copy(audio = a.audio?.copy(mark = NAME + a.sizeBytes)) })

        /** The size in bytes of the recording [text] stands for in a body to look at ([wireBody]), or null when it is anything else. */
        fun namedSize(text: String): Long? = if (text.length > MAX_NAME) null else NAMED.matchEntire(text)?.groupValues?.get(1)?.toLongOrNull()

        private const val MAX_NAME = 100

        /** A recording's bytes, or null when its file is gone, can't be read or is over the cap. */
        internal fun readSound(a: Part.Attachment, reader: AttachmentReader): ByteArray? {
            val file = File(a.path)
            return if (file.isFile && file.length() <= AudioInput.MAX_BYTES) reader.read(file, AudioInput.MAX_BYTES) else null
        }

        private fun List<Message>.mapRecordings(change: (Part.Attachment) -> Part.Attachment): List<Message> = map { m ->
            if (m.attachments.none { it.sound != null }) return@map m
            m.copy(parts = m.parts.map { p -> if (p is Part.Attachment && p.sound != null) change(p) else p })
        }
    }
}

/** [wire] as this request's HTTP body: its text, or with recordings in it a body that writes them as it is sent ([SoundParts]). */
internal fun ChatRequest.httpBody(wire: JsonObject): Any {
    val json = LlmJson.encodeToString(JsonObject.serializer(), wire)
    return sounds?.body(json) ?: json
}
