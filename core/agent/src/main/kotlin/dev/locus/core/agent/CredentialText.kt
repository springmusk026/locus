package dev.locus.core.agent

import dev.locus.core.model.KeyNames
import dev.locus.core.model.NameKind

/** Whether [text] starts as a header with a credential does (`Authorization: …`, `Bearer …`), or is a list of headers with one among them. */
internal fun readsAsCredential(text: String): Boolean {
    val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    return lines.isNotEmpty() && (credentialLine(lines.first()) || lines.all(HEADER::matches) && lines.any(::credentialLine))
}

private fun credentialLine(line: String): Boolean {
    val (name, value) = HEADER.matchEntire(line)?.destructured ?: return BEARER.matches(line) || line.startsWith("basic ", ignoreCase = true) && SCRUBBER.scrub(line) != line
    // "Password: ask Bo for the new one" is a sentence; a key is one word, or a scheme and one.
    return name.lowercase() in SIGN_IN_HEADERS || KeyNames.of(name) == NameKind.KEY && value.trim().split(' ').size <= 2
}

private val HEADER = Regex("""([A-Za-z][A-Za-z0-9_-]{0,63})\s*:\s*(\S.*)""")
private val BEARER = Regex("""(?i)bearer\s+\S+""")

/** Tells the ordinary words after "basic" from a credential. */
private val SCRUBBER = SecretScrubber()
private val SIGN_IN_HEADERS = setOf("authorization", "proxy-authorization", "cookie", "set-cookie")
