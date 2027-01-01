package dev.locus.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * The kinds of recording some provider takes (docs/design/audio-files.md). [format] is Chat Completions' name for it
 * (`input_audio.format`), [mimeType] the type it is sent as.
 */
@Serializable
enum class AudioType(val format: String, val mimeType: String, private val types: Set<String>, private val endings: Set<String>) {
    @SerialName("mp3")
    MP3("mp3", "audio/mpeg", setOf("audio/mpeg", "audio/mp3", "audio/mpeg3", "audio/x-mpeg"), setOf("mp3")),

    @SerialName("wav")
    WAV("wav", "audio/wav", setOf("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave"), setOf("wav")),

    @SerialName("m4a")
    M4A("m4a", "audio/mp4", setOf("audio/mp4", "audio/m4a", "audio/x-m4a", "audio/mp4a-latm"), setOf("m4a", "m4b")),

    @SerialName("ogg")
    OGG("ogg", "audio/ogg", setOf("audio/ogg", "audio/opus", "audio/x-opus+ogg", "application/ogg"), setOf("ogg", "oga", "opus")),

    @SerialName("flac")
    FLAC("flac", "audio/flac", setOf("audio/flac", "audio/x-flac"), setOf("flac")),

    @SerialName("aac")
    AAC("aac", "audio/aac", setOf("audio/aac", "audio/x-aac", "audio/aacp", "audio/aac-adts"), setOf("aac")),

    @SerialName("webm")
    WEBM("webm", "audio/webm", setOf("audio/webm"), emptySet()),

    @SerialName("aiff")
    AIFF("aiff", "audio/aiff", setOf("audio/aiff", "audio/x-aiff"), setOf("aif", "aiff")),
    ;

    companion object {
        /**
         * What a file is: by the type the app that shared it gave, or by its name when that says nothing about sound
         * (`application/octet-stream`). Null for anything else, a video or a picture with a misleading name included.
         */
        fun of(mimeType: String, name: String): AudioType? {
            val type = mimeType.substringBefore(';').trim().lowercase()
            val ending = name.substringAfterLast('.', "").lowercase()
            return entries.firstOrNull { type in it.types }
                ?: entries.firstOrNull { (type.startsWith("audio/") || type in VAGUE) && ending in it.endings }
        }

        private val VAGUE = setOf("", "application/octet-stream", "*/*")
    }
}

/**
 * What an attached recording is, read once when it is attached: its [type], and its length when the phone could read
 * it. Attachments from before recordings were sent have none, and go as they did then: as a file named in a note.
 */
@Serializable
data class AudioInfo(
    val type: AudioType,
    val durationMs: Long? = null,
    /** Set on a request's copy only, never stored: the model answering it gets a note, with why, instead of the sound. */
    @Transient val heldBack: AudioHold? = null,
    /** Set on a request's copy only, never stored: what stands for the sound in the request's JSON (core/llm `SoundParts`). */
    @Transient val mark: String? = null,
)

/** Why a recording's sound isn't in a request. */
enum class AudioHold(
    /** The reason as the model reads it, after "Its sound wasn't sent to you: ". */
    val words: String,
) {
    MODEL("the model answering now isn't able to listen"),
    TYPE("this model doesn't take this kind of recording"),
    SIZE("there is more sound in this chat than fits one request"),
    LENGTH("it is longer than this model takes"),
    REFUSED("the provider refused it"),
}

/** This recording as the chat has it, whatever was held back from one request; itself when it isn't a recording. */
val Part.Attachment.asAttached: Part.Attachment get() = if (audio?.heldBack == null) this else copy(audio = audio.copy(heldBack = null))

/** The recording's info when its sound is meant to be sent; null for any other file, or one held back. */
val Part.Attachment.sound: AudioInfo? get() = audio?.takeIf { it.heldBack == null }
