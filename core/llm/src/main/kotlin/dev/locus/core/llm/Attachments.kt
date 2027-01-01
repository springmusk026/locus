package dev.locus.core.llm

import dev.locus.core.model.AudioHold
import dev.locus.core.model.AudioInfo
import dev.locus.core.model.AudioType
import dev.locus.core.model.NoFollowFiles
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.sound
import java.io.File
import java.io.InputStream
import java.util.Base64

/** How an attachment is sent: inline image, inline PDF document, a recording's sound, or a note pointing at the workspace file. */
internal sealed interface AttachmentPayload {
    data class Image(val mimeType: String, val base64: String) : AttachmentPayload
    data class Pdf(val base64: String) : AttachmentPayload
    /** [base64] is the recording's mark in a request to send ([SoundParts]). [label] goes before the sound: which file it is, and that what is said in it isn't the user speaking. */
    data class Audio(val type: AudioType, val base64: String, val label: String) : AttachmentPayload
    data class Note(val text: String) : AttachmentPayload
}

private val IMAGE_TYPES = setOf("image/jpeg", "image/png", "image/gif", "image/webp")
private const val MAX_INLINE_BYTES = 5L * 1024 * 1024

internal fun note(a: Part.Attachment) =
    if (dev.locus.core.model.ConnectorPictures.isOne(a)) {
        // Never in the workspace: Locus's own copy, gone (a backup restored on another phone leaves it out).
        "[Picture ${toolImageLabel(a)} from an MCP server's reply: Locus's copy of it is gone, so it can't be shown. It isn't in the workspace.]"
    } else {
        "[Attached file: ${a.workspacePath} (${a.mimeType}, ${a.sizeBytes} bytes). It is in the workspace; read or process it with your tools.]" +
            a.audio?.heldBack?.let { " [Its sound wasn't sent to you: ${it.words}. Don't guess what is said in it.]" }.orEmpty()
    }

/**
 * [messages] for a model not known to see images: each MCP server's picture in a tool result is taken out and named in
 * a note after the result's text, the same note every time, so the request stays stable for the prompt cache. The
 * stored transcript is unchanged; view_image's images and the user's attachments stay. [messages] itself when none.
 */
fun withoutConnectorPictures(messages: List<Message>): List<Message> {
    if (messages.none { m -> m.parts.any { p -> p is Part.ToolResult && p.images.any(dev.locus.core.model.ConnectorPictures::isOne) } }) return messages
    return messages.map { m ->
        if (m.parts.none { p -> p is Part.ToolResult && p.images.any(dev.locus.core.model.ConnectorPictures::isOne) }) return@map m
        m.copy(parts = m.parts.map { p -> if (p is Part.ToolResult) withheld(p) else p })
    }
}

/**
 * [messages] as a model that sees ([vision]) and listens ([audio]) like this may get them: an MCP server's pictures only
 * when it is known to see, a recording's sound unless it is known not to listen.
 */
fun sendable(messages: List<Message>, vision: Support, audio: Support): List<Message> {
    val seen = if (vision == Support.YES) messages else withoutConnectorPictures(messages)
    return if (audio == Support.NO) AudioInput.without(seen, AudioHold.MODEL) else seen
}

private fun withheld(r: Part.ToolResult): Part.ToolResult {
    val (held, kept) = r.images.partition(dev.locus.core.model.ConnectorPictures::isOne)
    if (held.isEmpty()) return r
    return r.copy(content = r.content + "\n" + connectorPicturesNotSent(held), images = kept)
}

/** What a model not known to see images reads for an MCP server's pictures it isn't sent. */
fun connectorPicturesNotSent(held: List<Part.Attachment>): String =
    "[Not sent to you: ${held.joinToString("; ") { toolImageLabel(it) }}. The model answering now isn't known to see images, so Locus didn't send the server's pictures.]"

/** "chart.png, 1568×980": how a tool's image (view_image) is named in text the model reads. */
fun toolImageLabel(a: Part.Attachment): String =
    a.name + if (a.width != null && a.height != null) ", ${a.width}×${a.height}" else ""

/**
 * The text a model that gets no pixels from tool results reads for [images] (on-device models), or
 * null when there are none. Older results without images read exactly as before.
 */
fun toolImagesNotShown(images: List<Part.Attachment>): String? =
    if (images.isEmpty()) null
    else "[Not shown: ${images.joinToString("; ") { toolImageLabel(it) }}. This model can't see images in tool results.]"

/**
 * Reads an attachment's bytes for a request. The app reads a file in the workspace through the workspace,
 * so a link a Linux program put at its name, or a folder it swapped for one, is refused (#597;
 * docs/design/linux-isolation.md, "Closing the read race"); without it, [NoFollow] still refuses a link at
 * the file's own name.
 */
fun interface AttachmentReader {
    /** [file]'s bytes, or null when it is over [max] bytes, gone, or mustn't be read; the attachment then goes as a note. */
    fun read(file: File, max: Long): ByteArray?

    companion object {
        /** Opens the file with `O_NOFOLLOW` ([NoFollowFiles.opener]): a link at its own name is refused, folders on the way aren't checked. */
        val NoFollow = AttachmentReader { file, max ->
            runCatching { NoFollowFiles.opener.openRead(file.toPath()).use { readAtMost(it.input, max) } }.getOrNull()
        }

        /**
         * At most [max] bytes from [input], or null when there are more. Read into one array of the size [input] says it has, as a
         * growing one would hold a large recording two or three times over.
         */
        fun readAtMost(input: InputStream, max: Long): ByteArray? {
            var bytes = ByteArray(input.available().toLong().coerceAtMost(max).toInt().coerceAtLeast(BUFFER))
            var size = 0
            while (size <= max) {
                // Full: one more byte says whether that was all.
                val next = if (size < bytes.size) input.read(bytes, size, bytes.size - size) else input.read()
                when {
                    next < 0 -> return if (size == bytes.size) bytes else bytes.copyOf(size)
                    size < bytes.size -> size += next
                    else -> {
                        bytes = bytes.copyOf(minOf(size * 2L, max + 1).toInt())
                        bytes[size++] = next.toByte()
                    }
                }
            }
            return null
        }

        private const val BUFFER = 64 * 1024
    }
}

internal fun payload(a: Part.Attachment, allowPdf: Boolean, reader: AttachmentReader): AttachmentPayload {
    a.sound?.let { return audioPayload(a, it, reader) }
    val image = a.mimeType in IMAGE_TYPES
    val inlines = image || (allowPdf && a.mimeType == "application/pdf")
    val file = File(a.path)
    // Read once, through [reader], capped: the size seen here may not be the size of what is opened.
    val bytes = if (inlines && file.isFile && file.length() <= MAX_INLINE_BYTES) reader.read(file, MAX_INLINE_BYTES) else null
    val base64 = bytes?.let { Base64.getEncoder().encodeToString(it) }
    return when {
        base64 == null -> AttachmentPayload.Note(note(a))
        image -> AttachmentPayload.Image(a.mimeType, base64)
        else -> AttachmentPayload.Pdf(base64)
    }
}

/** A recording [AudioInput.fitted] let through: its mark in a request to send ([SoundParts]), or a note when its file is gone or grew past the cap since. */
private fun audioPayload(a: Part.Attachment, sound: AudioInfo, reader: AttachmentReader): AttachmentPayload {
    val data = sound.mark ?: SoundParts.readSound(a, reader)?.let { Base64.getEncoder().encodeToString(it) }
    return if (data == null) AttachmentPayload.Note(note(a)) else AttachmentPayload.Audio(sound.type, data, AudioInput.label(a, sound))
}
