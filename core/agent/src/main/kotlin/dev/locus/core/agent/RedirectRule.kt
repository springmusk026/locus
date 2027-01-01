package dev.locus.core.agent

import dev.locus.core.model.LocalNetwork
import kotlinx.coroutines.currentCoroutineContext
import java.net.IDN
import java.net.URLDecoder

/**
 * Whether a request the gates let go may follow a redirect. They looked at the address the model gave; where a server
 * sends it from there is the server's choice, and tells the next site only what that address said. So once a run has read
 * outside content or private data, a redirect to another site stops where the model could have made it: the address it
 * sent names that site, or has a query that could ([serversOwn]). It still passes if the same call to it would run
 * without asking ([Taint.holdsLink]). Otherwise the tool stops and names the address, and the model's own call to it goes
 * through every gate. Within one site ([SuffixList.sameSite]: http to https, `www.`, a login or download host), and back
 * to the site the call started at, it goes on. See docs/design/taint.md, "Redirects".
 */
class RedirectRule internal constructor(private val taint: TaintSeed, private val suffixes: SuffixList = PublicSuffixes) {
    /** Whether a GET the model sent to [start], and that got as far as [from], may go on to [to]. */
    fun follows(start: String, from: String, to: String): Boolean = sameSite(from, to) || sameSite(start, to) || serversOwn(start, to) ||
        !Taint.holdsLink(to, taint.sources, taint.privateReads, taint.trustedHosts, reached = emptySet())

    /** Whether nothing in [start] can have said where to go: it has no query but a plain switch, and doesn't name the site of [to]. */
    private fun serversOwn(start: String, to: String): Boolean {
        val query = start.substringBefore('#').substringAfter('?', "")
        val site = hostOf(to)?.let { suffixes.siteOf(it) ?: it }
        val said = generateSequence(start.substringAfter("://")) { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }.take(DECODINGS)
        return site != null && hostOf(start) != null && '#' !in start && (query.isEmpty() || query in SWITCHES) &&
            said.none { it.contains(site, ignoreCase = true) }
    }

    private fun hostOf(url: String): String? = LocalNetwork.plainHostOf(url)?.let(Taint::normal)?.let(::ascii)

    /** A name in its ASCII form, as servers write it; as it is where the two IDN standards differ on a letter. */
    private fun ascii(host: String): String =
        if (host.any { it in DIFFERING }) host else runCatching { IDN.toASCII(host, IDN.ALLOW_UNASSIGNED).lowercase() }.getOrDefault(host)

    private fun sameSite(from: String, to: String): Boolean {
        val (a, b) = listOf(from, to).map(::hostOf)
        return a != null && b != null && suffixes.sameSite(a, b)
    }

    companion object {
        /** The rule for the tool call this runs in, with the hosts trusted now. Outside a run nothing was read, so every redirect passes. */
        suspend fun ofCall(): RedirectRule {
            val run = currentCoroutineContext()[ToolCallContext]?.run
            val taint = run?.taint ?: TaintSeed(emptySet(), emptySet())
            return RedirectRule(taint.copy(trustedHosts = taint.trustedHosts + run?.trustedHosts?.invoke().orEmpty()))
        }

        /** What the model is told when a redirect to [to] isn't followed: [what] happened, and how to go on. The address is the server's text, so it is marked. */
        fun stopped(what: String, to: String): String =
            "$what Locus didn't follow it. If the task needs that address, open it with a call of its own, which is checked like any other:\n" +
                UntrustedContent.wrap(to.take(MAX_ADDRESS), UntrustedContent.note("the address the server named")) +
                if (to.length > MAX_ADDRESS) "\nThe address is cut here: it has ${to.length} characters, too many to pass on, so it won't work as it stands. Look for another way there." else ""

        private const val MAX_ADDRESS = 4_000
        private const val DECODINGS = 4
        private const val DIFFERING = "\u00DF\u03C2\u200C\u200D"

        /** Queries that only switch something, as in a link to a file's raw or downloaded form. */
        private val SWITCHES = setOf("raw=true", "raw=1", "download=true", "download=1", "download", "dl=1", "plain=1")
    }
}
