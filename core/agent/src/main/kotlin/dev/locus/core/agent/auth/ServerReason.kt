package dev.locus.core.agent.auth

import dev.locus.core.agent.SecretScrubber
import dev.locus.core.model.HiddenText

/**
 * A reason a sign-in server gives for an error (`error_description`, or the `error` code itself), made fit to
 * show in a message: characters a person can't see ([HiddenText]) and control characters taken out, credentials
 * replaced ([SecretScrubber]), and at most [MAX] characters. Both the redirect back from the browser and the token
 * endpoint's answers go through this, for MCP and ChatGPT sign-ins alike.
 */
object ServerReason {
    /** The longest server reason a message quotes. */
    const val MAX = 200

    private val scrubber = SecretScrubber()

    /** [raw] cleaned as above; empty when nothing readable is left. */
    fun clean(raw: String): String {
        val visible = HiddenText.strip(raw).map { if (it.isISOControl()) ' ' else it }.joinToString("")
        // Scrubbed before it's cut, so a credential cut in half can't slip through unrecognized.
        val scrubbed = scrubber.scrub(visible.replace(SPACES, " ").trim())
        if (scrubbed.length <= MAX) return scrubbed
        // Never end on half of a surrogate pair.
        val end = if (scrubbed[MAX - 1].isHighSurrogate()) MAX - 1 else MAX
        return scrubbed.substring(0, end).trimEnd()
    }

    /** The reason a redirect's [params] give for an error: `error_description`, else `error`; null when neither has one. */
    fun ofRedirect(params: Map<String, String>): String? =
        listOfNotNull(params["error_description"], params["error"]).map(::clean).firstOrNull { it.isNotEmpty() }

    private val SPACES = Regex("\\s+")
}
