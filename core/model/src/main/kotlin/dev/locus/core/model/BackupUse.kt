package dev.locus.core.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Which of the backup models (Settings → Models → Backup models) a project's or a chat's runs may move to when
 * the chat's own model can't answer (docs/design/fallbacks.md, "Per project and chat"). From the loosest to the
 * strictest, so [BackupRules.stricter] takes the later one. Read back as [NONE] when the name isn't known (a newer
 * value, a damaged file): the strictest, so an unknown value never sends a chat to more providers.
 */
@Serializable(with = BackupUseSerializer::class)
enum class BackupUse {
    /** The user's list as it is: the default, never stored. */
    LIST,

    /** Only the list's models on the chat's own provider: nothing goes to another company. */
    SAME_PROVIDER,

    /** No backup model: the run fails rather than move. */
    NONE,
}

/** [BackupUse] by name; a name it doesn't know is [BackupUse.NONE]. */
internal object BackupUseSerializer : KSerializer<BackupUse> {
    override val descriptor = PrimitiveSerialDescriptor("dev.locus.core.model.BackupUse", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: BackupUse) = encoder.encodeString(value.name)

    override fun deserialize(decoder: Decoder): BackupUse {
        val name = decoder.decodeString()
        return BackupUse.entries.firstOrNull { it.name == name } ?: BackupUse.NONE
    }
}

/**
 * Why a failed run had fewer backups than the user's list: [use] is what applied, set by the chat ([byChat]) or by
 * its project. The chat words it in the user's language from this; [english] is what the run's error, scheduled-run
 * notices, Telegram and receipts say.
 */
data class BackupLimit(val use: BackupUse, val byChat: Boolean) {
    /** The sentence that says what applied, then what the user can do. */
    val english: String get() = "$reason $next"

    private val reason: String get() = when {
        use == BackupUse.SAME_PROVIDER && byChat -> "This chat only allows backup models from the same provider."
        use == BackupUse.SAME_PROVIDER -> "This project only allows backup models from the same provider."
        byChat -> "Backup models are off for this chat."
        else -> "Backup models are off for this project."
    }

    private val next: String get() =
        if (byChat) "Try again, pick another model, or change it in this chat's options." else "Try again, pick another model, or change it in the project's settings."

    companion object {
        /** Between a failed run's own message and [english], where core adds it; the chat takes both off to word it. */
        const val SEPARATOR = "\n\n"
    }
}
