package dev.locus.core.agent.home

import dev.locus.core.model.LocalNetwork

/**
 * The descriptions Locus writes for MCP servers the user adds, saved in English (the model reads them in
 * `<available_connectors>`). They name only the server's host: never a user name, password, query or command
 * line, any of which can hold a key (#752). [safe] tidies a description saved before that rule.
 */
object ConnectorDescriptions {
    /** A remote MCP server's, followed by its host. */
    const val REMOTE = "MCP server at "

    /** A remote MCP server's when its address has no plain host to name. */
    const val REMOTE_UNNAMED = "MCP server."

    /** A local MCP server's. */
    const val LOCAL_SERVER = "Local MCP server, run in Linux."

    /** How a local MCP server's description began before #752: this, then its command (which can hold a key). */
    const val LOCAL_LEGACY = "Local MCP server: "

    /** The description for a remote server at [url]: its host only. */
    fun remote(url: String): String = LocalNetwork.plainHostOf(url)?.let { REMOTE + it } ?: REMOTE_UNNAMED

    /**
     * [description] without what an older Locus put in it from the address or command. A local server's command
     * goes; a remote server's is rebuilt from the host of [baseUrl], its address, so no user info, query or path
     * of it is left. Any other description, free text an agent or the user wrote included, is returned as it is.
     */
    fun safe(description: String, baseUrl: String): String = when {
        description.startsWith(LOCAL_LEGACY) -> LOCAL_SERVER
        generatedRemote(description) -> (LocalNetwork.plainHostOf(baseUrl) ?: LocalNetwork.hostOf(baseUrl))?.let { REMOTE + it } ?: REMOTE_UNNAMED
        else -> description
    }

    /** Whether [description] is one Locus wrote for a remote server: [REMOTE], then an address's text with no space in it. */
    private fun generatedRemote(description: String): Boolean =
        description.startsWith(REMOTE) && description.length > REMOTE.length && description.substring(REMOTE.length).none(Char::isWhitespace)
}
