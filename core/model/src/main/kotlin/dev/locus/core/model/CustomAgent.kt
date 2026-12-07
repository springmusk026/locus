package dev.locus.core.model

import kotlinx.serialization.Serializable

/**
 * An agent the user added by hand: any program that speaks the Agent Client Protocol on stdio
 * (docs/design/external-agents.md, "Custom agents"). [command] is one shell command line, run in Locus's
 * Linux or on the project's SSH machine; it is shown before every start. Sealed with the permissions
 * ([PolicySeal]): it runs a program, on the user's own machine over SSH, so a change made outside Locus
 * must not be able to swap it.
 */
@Serializable
data class CustomAgent(
    val id: String,
    val name: String,
    val command: String,
) {
    companion object {
        const val MAX_NAME = 40
        const val MAX_COMMAND = 500
        private const val ID_CHARS = 8

        /** A fresh id for a new custom agent. */
        fun newId(): String = "custom-" + java.util.UUID.randomUUID().toString().take(ID_CHARS)

        /** A command Locus will run: one line, not blank, within [MAX_COMMAND], no control characters. */
        fun cleanCommand(raw: String): String? {
            val c = raw.trim()
            if (c.isEmpty() || c.length > MAX_COMMAND || c.any { it.isISOControl() }) return null
            return c
        }

        fun cleanName(raw: String): String? = raw.trim().takeIf { it.isNotEmpty() && it.length <= MAX_NAME && it.none { c -> c.isISOControl() } }
    }
}
