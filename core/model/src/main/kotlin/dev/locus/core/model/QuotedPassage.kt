package dev.locus.core.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Part of an earlier reply the user quoted to comment on (docs/design/quote-reply.md). [text] is the passage as
 * Locus keeps it: cleaned of hidden characters, its markers broken up, and shortened to its start and end with a
 * line between when it was long ([omittedChars] says how much was left out). [comment] is what the user wrote about
 * this passage alone; it goes with the user's words, never inside the passage. [origin] is what the chat it came
 * from had read when it was quoted, so a quote that leaves that chat still counts for taint.
 */
@Serializable
data class QuotedPassage(
    val id: String,
    val text: String,
    val comment: String = "",
    val omittedChars: Int = 0,
    val origin: QuoteOrigin = QuoteOrigin.OUTSIDE,
)

/**
 * What a quote's chat had read when the quote was taken (core/agent `Taint.sourcesIn`): nothing, only the workspace's
 * own command output, or outside content. Read back as [OUTSIDE] when it isn't known (a newer value, a damaged
 * file), the strongest, so a quote never counts for less than it may be.
 */
@Serializable(with = QuoteOriginSerializer::class)
enum class QuoteOrigin { NONE, LOCAL, OUTSIDE }

/** [QuoteOrigin] by name; a name it doesn't know is [QuoteOrigin.OUTSIDE]. */
internal object QuoteOriginSerializer : KSerializer<QuoteOrigin> {
    override val descriptor = PrimitiveSerialDescriptor("dev.locus.core.model.QuoteOrigin", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: QuoteOrigin) = encoder.encodeString(value.name)

    override fun deserialize(decoder: Decoder): QuoteOrigin {
        val name = decoder.decodeString()
        return QuoteOrigin.entries.firstOrNull { it.name == name } ?: QuoteOrigin.OUTSIDE
    }
}
