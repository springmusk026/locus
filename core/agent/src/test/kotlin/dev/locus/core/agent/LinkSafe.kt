package dev.locus.core.agent

import dev.locus.core.agent.integrations.OutboundText
import dev.locus.core.model.LocalNetwork
import kotlin.test.assertTrue

/** The test's own reading of link-safe text: what a generous linkifier could still find in it. */
internal object LinkSafe {
    private val schemeLeft = Regex(
        "://|(?<![a-z0-9+.-])(?:https?|intent|javascript|data|file|mailto|sms|smsto|tel|ftp|wss?):(?!\\s)",
        RegexOption.IGNORE_CASE,
    )
    private val hostLike = Regex("[\\p{L}\\p{N}-]+(?:\\.[\\p{L}\\p{N}-]+)+")
    /** A web address as the strictest client ends it: at the first character outside the plain RFC 3986 ASCII set. */
    private val webUrl = Regex("https?://[A-Za-z0-9\\-._~:/?#@!$&*+,;=%]+", RegexOption.IGNORE_CASE)

    /** The test's own reading of a web address's authority: a host, then at most a port of digits, then its end. */
    private val wellFormed = Regex("^https?://(?:[\\p{L}\\p{N}.-]+|\\[[0-9A-Fa-f:.]+])(?::[0-9]{1,5})?(?:[/?#]|$)", RegexOption.IGNORE_CASE)

    /**
     * Fails when [sent] (read as an app would, [OutboundText.normalise]) still holds a host-like word that isn't
     * trusted, or a scheme outside an address on a trusted host. Generous on purpose: any dotted word counts.
     */
    fun assertLinkSafe(sent: String, trustedHosts: Set<String>, row: String = sent) {
        val read = OutboundText.normalise(sent)
        val rest = webUrl.replace(read) { m ->
            val link = m.value.trimEnd(*".,;:!?*_~".toCharArray())
            val host = LocalNetwork.plainHostOf(link)
            // Not on the parser under test alone: an authority it might misread still counts as untrusted here.
            if (host != null && wellFormed.containsMatchIn(link) && Taint.trusted(host, trustedHosts)) " " else m.value
        }
        val hosts = hostLike.findAll(rest).map { it.value }.filterNot { Taint.trusted(it, trustedHosts) }.toList()
        assertTrue(hosts.isEmpty(), "$row -> $sent: $hosts")
        val schemes = schemeLeft.findAll(rest).map { it.value }.toList()
        assertTrue(schemes.isEmpty(), "$row -> $sent: $schemes")
    }
}
