package dev.locus.core.model

/**
 * Something in Locus's Linux or tooling that failed, for "Fix with …" (docs/design/fix-with-agent.md): the screen
 * that shows the failure fills this in from what it already shows, and Locus turns it into a draft in a new chat.
 * Nothing here is sent anywhere by itself; the draft is built from it only when the user taps the action, and it is
 * scrubbed of secrets first.
 */
data class FixRequest(
    val kind: Kind,
    /** What failed, in the words the screen uses ("Installing Codex failed"). */
    val what: String,
    /** The command that ran, when there was one. */
    val command: String? = null,
    val exitCode: Int? = null,
    /** The end of its output, as the screen has it; trimmed and scrubbed again before it goes into the draft. */
    val log: String = "",
    /** A coding agent being installed: the draft names its packages and their versions. */
    val agentId: String? = null,
    /** A Linux service: its log is read from Locus's own copy when the draft is made. */
    val serviceId: String? = null,
) {
    enum class Kind {
        /** A coding agent's install in Locus's Linux. */
        AGENT_INSTALL,

        /** Setting up, repairing or reinstalling Locus's Linux itself. */
        LINUX_SETUP,

        /** Adding tools (Alpine packages) to Locus's Linux. */
        PACKAGES,

        /** A local MCP server that didn't start or stopped. */
        MCP_SERVER,

        /** A background program in Linux that crashed. */
        SERVICE,

        /** Output the user selected in the terminal. */
        TERMINAL,
    }
}
