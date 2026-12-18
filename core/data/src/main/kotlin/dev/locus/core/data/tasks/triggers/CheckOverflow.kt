package dev.locus.core.data.tasks.triggers

import dev.locus.core.agent.integrations.MAIL_SCAN_PER_CHECK
import dev.locus.core.model.TriggerSource

/**
 * What a polled check of ntfy or mail couldn't pass on (docs/design/event-triggers.md): [leftOut] matches
 * over the source's per-check cap, [unchecked] new items it never read (mail past the header limit).
 * These are Locus's own words with only counts in them, so a run gets them outside the event's untrusted text.
 */
internal data class CheckOverflow(val source: TriggerSource, val leftOut: Int, val unchecked: Int) {
    private fun plural(n: Int, noun: String) = if (n == 1) "$n $noun" else "$n ${noun}s"

    private fun was(n: Int) = if (n == 1) "was" else "were"

    /**
     * One or two sentences for the history and the run; null when nothing was left out. [ran] says whether
     * the check's matches start a run: a skipped match's row mustn't say a run got the newest ones.
     */
    fun sentence(ran: Boolean): String? = listOfNotNull(
        leftOut.takeIf { it > 0 }?.let { n ->
            val head = "${plural(n, "older matching ${source.noun}")} from this check ${was(n)} left out"
            val cap = cap(source)
            when {
                cap == null -> "$head."
                ran -> "$head: a check hands at most the newest $cap matches to its run."
                else -> "$head too (a check keeps at most the newest $cap matches)."
            }
        },
        unchecked.takeIf { it > 0 }?.let { n ->
            "${plural(n, "older new ${source.noun}")} in this check ${if (n == 1) "wasn't" else "weren't"} checked against the filter" +
                (scan(source)?.let { ": a check reads the headers of the newest $it only." } ?: ".")
        },
    ).joinToString(" ").ifEmpty { null }

    /** The same counts, short, after a history line's title: " · 5 more left out, 40 not checked", or "". */
    fun title(): String = listOfNotNull(
        leftOut.takeIf { it > 0 }?.let { "$it more left out" },
        unchecked.takeIf { it > 0 }?.let { "$it not checked" },
    ).joinToString(", ").let { if (it.isEmpty()) "" else " · $it" }

    companion object {
        /** How many matches one check of [source] passes on; null for a source without a cap. */
        fun cap(source: TriggerSource): Int? = when (source) {
            TriggerSource.NTFY -> NtfyEvents.MAX_PER_CHECK
            TriggerSource.MAIL -> MailEvents.MAX_PER_CHECK
            TriggerSource.CALENDAR, TriggerSource.APP -> null
        }

        /** How many new items one check of [source] reads before the filter, when it has such a limit. */
        fun scan(source: TriggerSource): Int? = if (source == TriggerSource.MAIL) MAIL_SCAN_PER_CHECK else null
    }
}
