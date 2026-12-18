package dev.locus.core.model

/**
 * A trigger history title Locus writes itself ([TriggerEventRecord.title]), as data. The row stores the
 * [english]; the Tasks screen reads it back with [parse] and words it in the app's language, so rows
 * stored by earlier versions ("3 calendar entrys") read too. Any other title is the event's own.
 */
sealed interface TriggerTitle {
    val english: String

    /** [count] events from [source] that didn't match, recorded as one row: "3 calendar entries". */
    data class Grouped(val source: TriggerSource, val count: Int) : TriggerTitle {
        override val english get() = "$count ${if (count == 1) source.noun else source.nouns}"
    }

    /** Several events that started one run: the first one's title and how many came with it. */
    data class WithMore(val first: String, val more: Int) : TriggerTitle {
        override val english get() = "$first (+$more more)"
    }

    companion object {
        private val MORE = Regex("^(.+) \\(\\+(\\d{1,6}) more\\)$")
        private val COUNT = Regex("^(\\d{1,6}) (.+)$")

        /** What [title], stored on a row from [source], says; null when it is the event's own title. */
        fun parse(source: TriggerSource, title: String): TriggerTitle? =
            MORE.matchEntire(title)?.let { m -> WithMore(m.groupValues[1], m.groupValues[2].toInt()) } ?: grouped(source, title)

        private fun grouped(source: TriggerSource, title: String): Grouped? {
            val m = COUNT.matchEntire(title) ?: return null
            // Earlier versions added an "s" to the noun ("3 calendar entrys", "4 event from another apps").
            val known = m.groupValues[2] in setOf(source.nouns, source.noun + "s", source.noun)
            return if (known) Grouped(source, m.groupValues[1].toInt()) else null
        }
    }
}
