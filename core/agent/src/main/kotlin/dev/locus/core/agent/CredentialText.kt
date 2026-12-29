package dev.locus.core.agent

import dev.locus.core.model.KeyNames
import dev.locus.core.model.NameKind

/**
 * Whether [text] is a header with a credential (`Authorization: Bearer …`, `Bearer …`), or a list of headers with one among them.
 * A message that only begins like one is no credential: hiding it would keep the rest of it from whoever is asked.
 */
internal fun readsAsCredential(text: String): Boolean {
    val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    return lines.any(::credentialLine) && lines.all { HEADER.matches(it) || credentialLine(it) }
}

private fun credentialLine(line: String): Boolean {
    val (name, value) = HEADER.matchEntire(line)?.destructured
        ?: return BEARER.matchEntire(line)?.let { looksLikeKey(it.groupValues[1]) } ?: (line.startsWith("basic ", ignoreCase = true) && SCRUBBER.scrub(line) != line)
    val words = value.trim().split(SPACES)
    val schemed = words.size > 1 && words.first().lowercase() in SCHEMES
    return when {
        name.lowercase() in SIGN_IN_HEADERS -> signsIn(if (schemed) words.drop(1) else words, schemed)
        // "Password: ask Bo for the new one" is a sentence; a key is one word, or a scheme and one.
        else -> KeyNames.of(name) == NameKind.KEY && words.size == if (schemed) 2 else 1
    }
}

/** Whether [words] are what a sign-in header holds: one after its scheme, one that looks like a key, or `name=value` pairs. "Cookie: banner overlaps" is a title. */
private fun signsIn(words: List<String>, schemed: Boolean): Boolean =
    words.all { '=' in it } || words.size == 1 && schemed || words.size <= 2 && looksLikeKey(words.last())

private fun looksLikeKey(word: String): Boolean = word.length >= KEY_LENGTH || word.any { it.isDigit() || it in "=+/_" }

private val HEADER = Regex("""([A-Za-z][A-Za-z0-9_-]{0,63})\s*:\s*(\S.*)""")
private val BEARER = Regex("""(?i)bearer\s+(\S+)""")
private val SPACES = Regex("""\s+""")

/** Longer than an ordinary word. */
private const val KEY_LENGTH = 16

/** Tells the ordinary words after "basic" from a credential. */
private val SCRUBBER = SecretScrubber()
private val SIGN_IN_HEADERS = setOf("authorization", "proxy-authorization", "cookie", "set-cookie")
private val SCHEMES = setOf("bearer", "basic", "digest", "token", "apikey", "negotiate", "aws4-hmac-sha256")
