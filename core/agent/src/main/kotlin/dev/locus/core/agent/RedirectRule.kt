package dev.locus.core.agent

import dev.locus.core.model.LocalNetwork
import kotlinx.coroutines.currentCoroutineContext

/**
 * Whether a request the gates let go may follow a redirect. They looked at the address the model gave, and what the user
 * said about that site says nothing about the next one. So once a run has read outside content or private data, a
 * redirect to another site passes only if the same call to it would run without asking ([Taint.holdsLink]). Otherwise
 * the tool stops and names the address, and the model's own call to it goes through every gate. Within one site
 * ([SuffixList.sameSite]: http to https, `www.`, a login or download host) it goes on. See docs/design/taint.md, "Redirects".
 */
class RedirectRule internal constructor(private val taint: TaintSeed, private val suffixes: SuffixList = PublicSuffixes) {
    /** Whether a GET sent to [from] may go on to [to]. */
    fun follows(from: String, to: String): Boolean = sameSite(from, to) ||
        !Taint.holdsLink(to, taint.sources, taint.privateReads, taint.trustedHosts, reached = emptySet())

    private fun sameSite(from: String, to: String): Boolean {
        val (a, b) = listOf(from, to).map { url -> LocalNetwork.plainHostOf(url)?.let(Taint::normal) }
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
            "$what Locus didn't follow it, and nothing was sent there. If the task needs that address, open it with a call of its own, which is checked like any other:\n" +
                UntrustedContent.wrap(to.take(MAX_ADDRESS), UntrustedContent.note("the address the server named"))

        private const val MAX_ADDRESS = 2_000
    }
}
