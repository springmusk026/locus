package dev.locus.feature.settings

/**
 * The titles a page's rows, switches, choices, fields and headings have in its source: every string resource in the call's
 * title, wherever that argument stands and whatever it depends on ("if (saved) … else …"). A row whose title is data (a
 * provider's name) has none.
 */
internal object RowTitles {
    /** Anything called a row, field, option or choice, and headings, so a new kind is seen without being named here. */
    private val CALL = Regex("""(?<!fun )(?<!\.)\b(SectionLabel|SwitchLine|Segmented|Choice|[A-Z]\w*(?:Row|Field|Option))\(""")
    private val STRING = Regex("""\bR\.string\.(\w+)""")
    private val NAMED = Regex("""^\s*(\w+) = """)
    private val TITLES = setOf("title", "label", "options")

    fun of(source: String): List<String> = CALL.findAll(source).flatMap { call ->
        val arguments = arguments(source, call.range.last)
        val shown = arguments.filterIndexed { at, text ->
            val name = NAMED.find(text)?.groupValues?.get(1)
            if (name != null) name in TITLES else at == 0 || call.groupValues[1] == "Segmented"
        }
        shown.flatMap { text -> STRING.findAll(text).map { it.groupValues[1] } }
    }.toList()

    /** The arguments of the call whose bracket opens at [open], as written. */
    private fun arguments(source: String, open: Int): List<String> {
        val found = mutableListOf<String>()
        var depth = 0
        var start = open + 1
        var at = open
        do {
            when (source[at]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                '"' -> at = endOfText(source, at)
                '/' -> if (source[at + 1] == '/') at = source.indexOf('\n', at)
            }
            if (depth == 0 || depth == 1 && source[at] == ',') {
                found += source.substring(start, at)
                start = at + 1
            }
            at++
        } while (depth > 0)
        return found
    }

    /** The closing quote of the text that opens at [open]. */
    private fun endOfText(source: String, open: Int): Int {
        if (source.startsWith(RAW, open)) return source.indexOf(RAW, open + RAW.length) + RAW.length - 1
        var at = open + 1
        while (source[at] != '"') at += if (source[at] == '\\') 2 else 1
        return at
    }

    private const val RAW = "\"\"\""
}
