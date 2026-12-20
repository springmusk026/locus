package dev.locus.core.agent.integrations

import dev.locus.core.agent.Taint
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.model.LocalNetwork

/**
 * Link-safe sending for one message ([OutboundText]): the hosts that may stay links, and the checks each reach-me
 * channel runs on what it actually sends, after its own cutting and splitting. A channel given a guard also sends
 * plain text (no Markdown, HTML or entities), so nothing in the text can make a link of its own.
 *
 * Who gets one: a notify_me from a run that read outside content or private data, or that nobody can be asked in
 * ([forCall]); every task result sent to the channels, and every remote-mode answer ([keepingHostsIn]); approvals
 * mirrored to Telegram (no trusted host at all).
 */
class OutboundGuard(val trusted: Set<String>) {
    /** [text] made link-safe. */
    fun text(text: String): String = OutboundText.neutralise(text, trusted)

    /** The tap target, when it is a plain web address on a trusted host; anything else is dropped. */
    fun click(link: String?): String? {
        val url = link?.trim()?.takeIf { WEB.containsMatchIn(it) && it.none(Char::isWhitespace) } ?: return null
        return url.takeIf { LocalNetwork.plainHostOf(it)?.let { host -> Taint.trusted(host, trusted) } == true }
    }

    /**
     * [text] made link-safe within [max] (as [size] measures it): checked, cut with [cut] if it outgrew [max], and the
     * cut checked again, since a cut can change an address's host.
     */
    fun fit(text: String, max: Int, size: (String) -> Int = String::length, cut: (String, Int) -> String = String::take): String {
        val safe = text(text)
        if (size(safe) <= max) return safe
        val once = text(cut(safe, max))
        return if (size(once) <= max) once else text(cut(safe, max / GROWTH))
    }

    /**
     * Each of [parts] (a channel's messages, after it split the text) checked again as sent. A part that outgrew [limit]
     * is split once more with [split], small enough that no piece can.
     */
    fun parts(parts: List<String>, limit: Int, split: (String, Int) -> List<String>): List<String> = parts.flatMap { part ->
        val safe = text(part)
        if (safe.length <= limit) listOf(safe) else split(safe, limit / GROWTH).map(::text)
    }

    companion object {
        /** How much longer link-safe text can be than what it was made from (a `.` becomes `[.]`). */
        private const val GROWTH = 3

        private val WEB = Regex("^https?://", RegexOption.IGNORE_CASE)

        /**
         * The guard for a tool call, from its run ([ToolCallContext.run]): one when the run has read outside content or
         * private data, or nobody can be asked in it (a background task, a read-only chat), trusting the hosts the user
         * named and set up. Null for any other run, and outside one.
         */
        suspend fun forCall(context: ToolCallContext?): OutboundGuard? {
            val run = context?.run ?: return null
            val taint = run.taint
            val read = taint != null && (taint.sources.isNotEmpty() || taint.privateReads.isNotEmpty())
            return if (read || run.readOnly) OutboundGuard(taint?.trustedHosts.orEmpty() + run.trustedHosts?.invoke().orEmpty()) else null
        }

        /**
         * A guard for text that was already made link-safe for its run ([OutboundText.neutralise]): it trusts exactly
         * the hosts still intact in [texts], so the checks after cutting keep those and break anything a cut made.
         */
        fun keepingHostsIn(texts: List<String?>): OutboundGuard = OutboundGuard(texts.filterNotNull().flatMapTo(mutableSetOf(), OutboundText::intactHosts))
    }
}

/** [text] as a channel sends it: link-safe with a guard, as it is without one. */
internal fun OutboundGuard?.shown(text: String): String = this?.text(text) ?: text

/** A title already made one line and cut, as a channel sends it: link-safe within the title's length with a guard. */
internal fun OutboundGuard?.shownTitle(title: String?): String? = if (this == null) title else title?.let { fit(it, Telegram.TITLE_CHARS) }

/** A tap target already checked to be a web address, as a channel sends it: with a guard, only on a trusted host. */
internal fun OutboundGuard?.shownClick(link: String?): String? = if (this == null) link else click(link)
