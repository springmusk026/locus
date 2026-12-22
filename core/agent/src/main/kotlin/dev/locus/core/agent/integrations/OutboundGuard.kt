package dev.locus.core.agent.integrations

import dev.locus.core.agent.Taint
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.model.LocalNetwork
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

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

    /**
     * The tap target, when all of it is a plain web address on a trusted host, written only as a kept address may be
     * ([OutboundText.URL_TAIL]) and unchanged when made link-safe; anything else is dropped.
     */
    fun click(link: String?): String? {
        val url = link?.trim() ?: return null
        val host = CLICK.matchEntire(url)?.groupValues?.get(1)?.trim('[', ']')
        val plain = LocalNetwork.plainHostOf(url)
        val ok = host != null && plain != null && Taint.trusted(host, trusted) && Taint.trusted(plain, trusted) && text(url) == url
        return url.takeIf { ok }
    }

    /**
     * [text] made link-safe within [max] (as [size] measures it): checked, cut with [cut] if it outgrew [max], and the
     * cut checked again, since a cut can change an address's host.
     */
    fun fit(text: String, max: Int, size: (String) -> Int = String::length, cut: (String, Int) -> String = String::take): String {
        val safe = text(text)
        var out = safe
        var room = max
        // Each try cuts shorter, by at least as much as the last one was over, and is checked again as it would be sent.
        while (size(out) > max && room > 0) {
            out = text(cut(safe, room))
            room -= maxOf(1, size(out) - max)
        }
        return if (size(out) <= max) out else ""
    }

    /**
     * Each of [parts] (a channel's messages, after it split the text) checked again as sent. A part that outgrew [limit]
     * is split once more with [split], and each piece fitted to [limit]. More than [maxParts] are cut back to that many
     * the way the channel cuts ([Telegram.parts]), the last one saying so and checked again.
     */
    fun parts(parts: List<String>, limit: Int, maxParts: Int, split: (String, Int) -> List<String>): List<String> {
        val all = parts.flatMap { part ->
            val safe = text(part)
            if (safe.length <= limit) listOf(safe) else split(safe, limit / GROWTH).map { fit(it, limit) }
        }
        if (all.size <= maxParts) return all
        val last = fit(all[maxParts - 1], limit - Telegram.TRUNCATED_ROOM).trimEnd() + Telegram.TRUNCATED_NOTE
        return all.take(maxParts - 1) + fit(last, limit)
    }

    /**
     * A guard set for a call run outside a run, from its chat's history: Run anyway on an idle chat that read outside
     * content or private data ([current]).
     */
    class ForChat(val guard: OutboundGuard) : AbstractCoroutineContextElement(ForChat) {
        companion object Key : CoroutineContext.Key<ForChat>
    }

    companion object {
        /** How much longer link-safe text can be than what it was made from (a `.` becomes `[.]`). */
        private const val GROWTH = 3

        /**
         * A whole tap target: a web scheme, a host, and nothing after it but a port of digits, then a path or query read
         * as a kept address is ([OutboundText.URL_TAIL]). An address with a malformed port is not one.
         */
        private val CLICK = Regex(
            "^https?://([\\p{L}\\p{N}\\p{M}.-]{1,253}+|\\[[0-9A-Fa-f:.]{2,64}+])(?::[0-9]{1,5}+)?(?:${OutboundText.URL_TAIL})?+$",
            RegexOption.IGNORE_CASE,
        )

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
         * The guard for the call running now: its run's ([forCall]), or, for a call run outside a run (Run anyway on
         * an idle chat), the one set from the chat's history ([ForChat]). Null when neither gives one.
         */
        suspend fun current(): OutboundGuard? {
            val context = currentCoroutineContext()
            return forCall(context[ToolCallContext]) ?: context[ForChat]?.guard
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

/**
 * A tap target already checked to be a web address, as a channel sends it: with a guard, only on a trusted host, and
 * checked as text too, since some channels print it.
 */
internal fun OutboundGuard?.shownClick(link: String?): String? = if (this == null) link else click(link)?.let(::text)
