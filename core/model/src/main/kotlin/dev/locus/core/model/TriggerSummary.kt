package dev.locus.core.model

/**
 * What a trigger waits for, as data ([TaskTrigger.summaryData]): how it starts and the filters after it,
 * in order. The Tasks screen words it in the app's language; [english] is [TaskTrigger.summary], which
 * the model and the logs read (docs/design/localization.md, "Text from the engine").
 */
data class TriggerSummary(val start: Start, val filters: List<Filter> = emptyList()) {

    /** What happens. */
    sealed interface Start {
        val english: String

        data object CalendarStarts : Start {
            override val english get() = "When a calendar entry starts"
        }

        data class CalendarBefore(val minutes: Int) : Start {
            override val english get() = "$minutes min before a calendar entry"
        }

        data object NtfyArrives : Start {
            override val english get() = "When an ntfy message arrives"
        }

        data object MailArrives : Start {
            override val english get() = "When mail arrives"
        }

        /** [eventName] null for any event. */
        data class AppSends(val eventName: String?) : Start {
            override val english get() = "When another app sends" + (eventName?.let { " “$it”" } ?: " an event")
        }
    }

    /** What it has to be; the values are the user's, trimmed. */
    sealed interface Filter {
        val english: String

        /** A calendar entry's or an ntfy message's words. */
        data class With(val words: String) : Filter {
            override val english get() = " with “$words”"
        }

        data class InCalendar(val name: String) : Filter {
            override val english get() = " in $name"
        }

        data class OnTopic(val topic: String) : Filter {
            override val english get() = " on $topic"
        }

        data class From(val who: String) : Filter {
            override val english get() = " from “$who”"
        }

        /** A mail's subject words. */
        data class About(val words: String) : Filter {
            override val english get() = " about “$words”"
        }
    }

    val english: String get() = start.english + filters.joinToString("") { it.english }

    companion object {
        /** [trigger]'s summary. */
        fun of(trigger: TaskTrigger): TriggerSummary = with(trigger) {
            val words = contains.trim().ifEmpty { null }
            when (source) {
                TriggerSource.CALENDAR -> TriggerSummary(
                    if (minutesBefore <= 0) Start.CalendarStarts else Start.CalendarBefore(minutesBefore),
                    listOfNotNull(words?.let(Filter::With), calendar.trim().ifEmpty { null }?.let(Filter::InCalendar)),
                )
                TriggerSource.NTFY -> TriggerSummary(Start.NtfyArrives, listOfNotNull(topicShort?.let(Filter::OnTopic), words?.let(Filter::With)))
                TriggerSource.MAIL -> TriggerSummary(Start.MailArrives, listOfNotNull(from.trim().ifEmpty { null }?.let(Filter::From), words?.let(Filter::About)))
                TriggerSource.APP -> TriggerSummary(Start.AppSends(eventName.trim().ifEmpty { null }))
            }
        }
    }
}
