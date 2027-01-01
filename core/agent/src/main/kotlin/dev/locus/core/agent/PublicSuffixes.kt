package dev.locus.core.agent

import dev.locus.core.model.LocalNetwork
import java.net.IDN

/**
 * The Public Suffix List (https://publicsuffix.org): names under which anyone can register or host a
 * site, such as `com`, `co.uk`, `github.io`, `vercel.app` and `pages.dev`. [Taint.trusted] uses it so that
 * a user naming one of these doesn't make every stranger's site under it a host they named
 * (docs/design/taint.md, "Shared hosting domains").
 *
 * The list is a snapshot bundled as `public_suffix_list.dat` beside this class (rules only, with the
 * list's version; how to refresh it is in the file's header). It is read once, on first use.
 */
internal object PublicSuffixes : SuffixList({
    PublicSuffixes::class.java.getResourceAsStream("public_suffix_list.dat")?.use { it.readBytes().toString(Charsets.UTF_8) }
})

/** The rules [read] returns, in the list's own format; null, or a failure, is a list that couldn't be read. */
internal open class SuffixList(private val read: () -> String?) {
    private class Rules(val exact: Set<String>, val wildcard: Set<String>, val exception: Set<String>, val loaded: Boolean) {
        /** Every name a rule ends in: some top-level domains, such as `za`, only have rules for names under them. */
        val domains: Set<String> = (exact + wildcard + exception).mapTo(HashSet()) { it.substringAfterLast('.') }
    }

    private val rules: Rules by lazy(::load)

    /**
     * Whether [host] is a public suffix by the list's algorithm: a rule matches it exactly, or a wildcard
     * rule (`*.ck`) matches it and no exception rule (`!www.ck`) does. Any single label is one (the list's
     * implied `*` rule). If the bundled list couldn't be read, every name counts as one, so nothing is
     * trusted by being under a name the user typed.
     */
    fun isPublicSuffix(host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        return when {
            h.isEmpty() -> false
            '.' !in h || !rules.loaded -> true
            h in rules.exception -> false
            else -> h in rules.exact || h.substringAfter('.') in rules.wildcard
        }
    }

    /**
     * Whether [host] is no longer than a name someone registers (`example.com`, `me.github.io`) or a public suffix
     * itself: it has no label in front that its owner can make up. False when the list couldn't be read, so a
     * decision that lets such a name pass asks instead ([isPublicSuffix] answers true there, which would let all pass).
     */
    fun isSiteName(host: String): Boolean =
        rules.loaded && (isPublicSuffix(host) || isPublicSuffix(host.lowercase().trimEnd('.').substringAfter('.')))

    /**
     * Whether [a] and [b] are one host, or two under the same registered name (`example.com` and `login.example.com`).
     * Addresses and names on the local network are only ever the same as themselves, and so is every host when the
     * list couldn't be read.
     */
    fun sameSite(a: String, b: String): Boolean = a == b || (rules.loaded && siteOf(a)?.let { it == siteOf(b) } == true)

    /** The registered name [host] is under: its longest public suffix and one label more. */
    private fun siteOf(host: String): String? {
        if (HostName.isAddress(host) || LocalNetwork.isLocalHost(host)) return null
        val tails = generateSequence(host) { h -> h.substringAfter('.', "").ifEmpty { null } }
        return tails.zipWithNext().firstOrNull { (_, parent) -> isPublicSuffix(parent) }?.first?.takeUnless(::isPublicSuffix)
    }

    /**
     * Whether [label] is a top-level domain on the list (`com`, `md`, `zip`), as written or as punycode. If the bundled
     * list couldn't be read, every label counts as one.
     */
    fun isTopLevelDomain(label: String): Boolean {
        val l = label.lowercase()
        val r = rules
        return !r.loaded || l in r.domains
    }

    private fun load(): Rules {
        val exact = HashSet<String>(16_384)
        val wildcard = HashSet<String>()
        val exception = HashSet<String>()
        val text = runCatching(read).getOrNull() ?: return Rules(exact, wildcard, exception, loaded = false)
        text.lineSequence().forEach { line ->
            val rule = line.trim().substringBefore(' ').lowercase()
            if (rule.isEmpty() || rule.startsWith("//")) return@forEach
            // Rules are written in Unicode; hosts arrive as typed or as punycode, so keep both forms.
            val forms = setOf(rule, runCatching { IDN.toASCII(rule, IDN.ALLOW_UNASSIGNED).lowercase() }.getOrDefault(rule))
            forms.forEach { r ->
                when {
                    r.startsWith("!") -> exception += r.substring(1)
                    r.startsWith("*.") -> wildcard += r.substring(2)
                    else -> exact += r
                }
            }
        }
        return Rules(exact, wildcard, exception, loaded = exact.isNotEmpty())
    }
}
