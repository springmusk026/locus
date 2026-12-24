package dev.locus.core.model

import kotlinx.serialization.Serializable

/**
 * Settings → Agent → "Say an AI agent wrote it" (docs/design/ai-marks.md): whether Locus adds a line to the email and
 * GitHub posts the agent writes to other people, and the name the email line gives. Not sealed: it grants the agent nothing.
 */
@Serializable
data class AiDisclosure(
    val enabled: Boolean = true,
    /** Who the agent acts for, typed by the user for this line only. Empty: the line names nobody. */
    val name: String = "",
) {
    companion object {
        const val MAX_NAME = 80

        /** [text] on one line without control characters, so a pasted name can't add lines to a mail. */
        fun cleanName(text: String): String =
            text.map { if (it.isISOControl() || it.isWhitespace()) ' ' else it }.joinToString("").replace(Regex(" {2,}"), " ").trim().take(MAX_NAME).trim()
    }
}
