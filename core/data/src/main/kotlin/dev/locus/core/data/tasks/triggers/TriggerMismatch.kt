package dev.locus.core.data.tasks.triggers

/**
 * Why an event didn't match its trigger ([TriggerRules.mismatchOf]), as data: the Tasks screen words it
 * in the app's language, and [english] is what the history, the logs and another app's reply say.
 */
sealed interface TriggerMismatch {
    val english: String

    /** The filter's [word] isn't in the event's text. */
    data class MissingWord(val word: String) : TriggerMismatch {
        override val english get() = "it doesn't mention “$word”"
    }

    data object OtherCalendar : TriggerMismatch {
        override val english get() = "it's in another calendar"
    }

    /** An ntfy message below the trigger's lowest priority. */
    data class LowPriority(val priority: Int, val min: Int) : TriggerMismatch {
        override val english get() = "its priority is $priority, below $min"
    }

    data object OtherSender : TriggerMismatch {
        override val english get() = "it's from someone else"
    }

    /** Another app sent an event with another name ([eventName], cut to 60 characters). */
    data class OtherEvent(val eventName: String) : TriggerMismatch {
        override val english get() = "it's another event (“$eventName”)"
    }

    /** The app that sent it isn't on the trigger's list, or Android didn't name it. */
    data object AppNotAllowed : TriggerMismatch {
        override val english get() = "the app isn't allowed"
    }
}
