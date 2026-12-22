package dev.locus.core.data.backup

import dev.locus.core.agent.AuditRedactor
import java.net.URLDecoder

/**
 * An address as a backup without keys keeps it (#709, #827): without its user and password, and with
 * [ConnectorAddresses.REMOVED] for the value of a key-like query or fragment parameter (its name percent-decoded
 * first), a parameter whose value is itself an address that holds a key, and a path or fragment part that holds a
 * key-shaped run, also inside `bot<id>:<token>` or after percent-decoding. [ConnectorAddresses.scrub] then runs
 * `SecretScrubber` over the result.
 */
internal object AddressSecrets {
    private const val REMOVED = ConnectorAddresses.REMOVED
    private const val SCHEME_END = "://"

    /** How far addresses inside query values are followed. */
    private const val MAX_DEPTH = 4

    /** Where a key-shaped run inside one path part, parameter value or fragment ends. */
    private val PART_BREAK = Regex("[:=,;@+/ ]")

    /** An address in free text: a scheme, `://`, then up to the next space or quote, without a sentence's last punctuation. */
    val ADDRESS = Regex("""[A-Za-z][A-Za-z0-9+.-]{0,31}+://[^\s"'<>]*[^\s"'<>.,;:!?)\]]""")

    /** [url] cleaned; anything that isn't an address as it was. */
    fun scrub(url: String, depth: Int = 0): String {
        val schemeEnd = url.indexOf(SCHEME_END).takeIf { it > 0 }?.plus(SCHEME_END.length) ?: return url
        val rest = url.substring(schemeEnd)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd).substringAfterLast('@')
        val tail = rest.substring(authorityEnd)
        val fragment = if ('#' in tail) "#" + fragment(tail.substringAfter('#'), depth) else ""
        val beforeFragment = tail.substringBefore('#')
        val path = beforeFragment.substringBefore('?').split('/').joinToString("/") { if (keyIn(it)) REMOVED else it }
        val query = if ('?' in beforeFragment) "?" + parameters(beforeFragment.substringAfter('?'), depth) else ""
        return url.substring(0, schemeEnd) + authority + path + query + fragment
    }

    /** A fragment: `name=value&…` like a query (OAuth's `#access_token=…`), else one part. */
    private fun fragment(text: String, depth: Int): String = when {
        '=' in text -> parameters(text, depth)
        keyIn(text) -> REMOVED
        else -> text
    }

    private fun parameters(text: String, depth: Int): String = text.split('&').joinToString("&") { parameter(it, depth) }

    private fun parameter(parameter: String, depth: Int): String {
        val name = parameter.substringBefore('=')
        val value = parameter.substringAfter('=', "")
        val decodedName = decoded(name)
        val decodedValue = decoded(value)
        val keyName = AuditRedactor.kindOfKey(decodedName) != null || decodedName.lowercase() in ConnectorAddresses.KEY_NAMES ||
            KeyNames.of(decodedName) != NameKind.PLAIN
        val nestedKey = SCHEME_END in decodedValue && (depth >= MAX_DEPTH || ConnectorAddresses.scrub(decodedValue, depth + 1) != decodedValue)
        val holdsKey = keyName || nestedKey || keyIn(value)
        return if (value.isNotEmpty() && holdsKey) "$name=$REMOVED" else parameter
    }

    /** Whether [part] (a path part, a parameter's value) is a key or holds one, as written or percent-decoded. */
    private fun keyIn(part: String): Boolean = ConnectorAddresses.looksLikeKey(part) ||
        listOf(part, decoded(part)).any { text -> text.split(PART_BREAK).any(ConnectorAddresses::looksLikeKey) }

    private fun decoded(text: String): String =
        if ('%' in text || '+' in text) runCatching { URLDecoder.decode(text, Charsets.UTF_8.name()) }.getOrDefault(text) else text
}
