package dev.locus.core.agent.mcp

import dev.locus.core.model.LocalNetwork
import io.ktor.http.Url

/** Which site ([page]) the user is about to sign in at for the MCP server on [server], both as hosts. */
data class SignInPage(val server: String, val page: String)

/** The addresses an MCP server's sign-in metadata names: which may be used, and which the user confirms (docs/design/mcp-connectors.md). */
object SignInAddresses {
    /**
     * Whether an address that [serverUrl]'s metadata names may be used: HTTPS to another machine. Only a server on
     * this phone itself (a local development server) may name addresses on this phone, plain http included.
     */
    fun isSecure(url: String, serverUrl: String): Boolean {
        val u = runCatching { Url(url) }.getOrNull() ?: return false
        val onPhone = LocalNetwork.isLoopback(u.host)
        val serverOnPhone = runCatching { LocalNetwork.isLoopback(Url(serverUrl).host) }.getOrDefault(false)
        return when (u.protocol.name) {
            "https" -> !onPhone || serverOnPhone
            "http" -> onPhone && serverOnPhone
            else -> false
        }
    }

    /** The sign-in page [discovery] found for [serverUrl], for the user to confirm; null when it's on the server's own host. */
    fun page(serverUrl: String, discovery: McpOAuth.Discovery): SignInPage? =
        SignInPage(shownHost(serverUrl), shownHost(discovery.server.authorizationEndpoint)).takeIf { it.server != it.page }

    /** [url]'s host as it is looked up: lower case, and letters outside ASCII as punycode, so lookalikes show. */
    private fun shownHost(url: String): String = Url(url).host.lowercase().let { h -> runCatching { java.net.IDN.toASCII(h) }.getOrDefault(h) }
}
