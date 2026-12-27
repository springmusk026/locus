package dev.locus.core.model

/**
 * Whether the model a reply names is another one than the request asked for (docs/design/cost.md, "The model that
 * answered"). Providers name the exact version that ran, so a dated snapshot or an alias's target is the same model:
 * saying "answered by" there would mark ordinary chats.
 */
object ServedModel {
    /** Aliases whose target can't be told from its name. `gpt-5.6`: "The `gpt-5.6` alias routes requests to GPT-5.6 Sol" (https://developers.openai.com/api/docs/models/gpt-5.6, read 2026-12-27). */
    private val ALIASES = mapOf("gpt-5.6" to "gpt-5.6-sol")

    /** How a snapshot is dated, with what each part is: `2025-08-07` or `20250929`, `11-2025`, `0709` or `07-25`, and `2411`. */
    private val DATES = listOf(
        "ymd" to Regex("""(20\d{2})-?([01]\d)-?([0-3]\d)"""),
        "my" to Regex("""([01]\d)-(20\d{2})"""),
        "md" to Regex("""(0[1-9]|1[0-2])-?(0[1-9]|[12]\d|3[01])"""),
        "ym" to Regex("""(2[3-9])(0[1-9]|1[0-2])"""),
    )
    private val ANY_DATE = DATES.joinToString("|") { (_, date) -> date.pattern }

    /** A date at the end, or Google's `-001`; else one in the middle (`grok-4.20-0309-reasoning`). */
    private val DATE_LAST = Regex("""[-_@.]($ANY_DATE|00\d)$""")
    private val DATE_INSIDE = Regex("""[-_@.]($ANY_DATE)(?=[-_@.])""")

    /** Parameter and expert counts of open models: `-480b`, `-a35b`, `-128e`, `-8x7b`. */
    private val SIZE = Regex("""(?<=[-_])(?:a?\d+(?:\.\d+)?b|\d+x\d+b|\d+e)(?=[-_]|$)""")

    /** Release stages, which come and go while the model stays the same. */
    private val STAGES = setOf("latest", "preview", "beta", "exp", "experimental")
    private val VERSION = Regex("""v?(\d+)""")
    private val SEPARATORS = Regex("[^a-z0-9]+")

    /** The model in [answered] when it's another one than [asked]; null when it's the same one, or none is named. */
    fun other(asked: String, answered: String?): String? =
        answered?.trim()?.takeIf { it.isNotEmpty() && !ModelRouter.isRouter(it) && !same(asked, it) }

    private fun same(asked: String, answered: String): Boolean {
        val a = Name.of(asked)
        val b = Name.of(answered)
        // A `-latest` alias names no version of its own: what answers is what it points to.
        if (a == b || "latest" in a.all || ALIASES[a.base] == b.base) return true
        val versions = a.versions == b.versions || a.versions.isEmpty()
        return versions && sameWords(a, b) && (a.sizes.isEmpty() || a.sizes == b.sizes) && (a.tag == null || b.tag == null || a.tag == b.tag) && agree(a.date, b.date)
    }

    /**
     * The same words, or the full id of a short one: `llama-4-maverick` is `llama-4-maverick-17b-128e-instruct`, and
     * `grok-4.20` is `grok-4.20-0309-reasoning` (https://docs.grok.com/docs/models/grok-4.20-0309-reasoning, read 2026-12-27).
     * Without a parameter count or a date beside it the extra word is another model's: `sonar-reasoning-pro` isn't `sonar-pro`.
     */
    private fun sameWords(a: Name, b: Name): Boolean = a.words == b.words ||
        b.sizes.isNotEmpty() && (a.words + "instruct").sorted() == b.words ||
        b.date != null && (a.words + "reasoning").sorted() == b.words

    /** Whether two dates say nothing different: a part that one leaves out is left open ("2507" and "07-25"). */
    private fun agree(a: Map<Char, String>?, b: Map<Char, String>?) = a == null || b == null || a.all { (part, value) -> (b[part] ?: value) == value }

    /**
     * An id's parts. [words] are sorted, because OpenRouter writes `claude-sonnet-4.5` as `claude-4.5-sonnet` in a
     * dated id; [versions] keep their order, so 5.1 isn't 1.5. An empty [sizes] leaves the parameter count open.
     */
    private data class Name(
        val base: String,
        val words: List<String>,
        val sizes: List<String>,
        val versions: List<String>,
        val tag: String?,
        val date: Map<Char, String>?,
    ) {
        val all get() = SEPARATORS.split(base)

        companion object {
            fun of(id: String): Name {
                // Without the preset after it, the vendor or `models/` before it, and with OpenRouter's or Ollama's `:variant` apart.
                val name = ModelRouter.withoutPreset(id.trim().lowercase()).substringAfterLast('/')
                val base = name.substringBefore(':')
                val date = DATE_LAST.find(base) ?: DATE_INSIDE.find(base)
                val undated = date?.let { base.removeRange(it.range) } ?: base
                val parts = SEPARATORS.split(SIZE.replace(undated, "")).filter { it.isNotEmpty() && it !in STAGES }
                val (numbers, words) = parts.partition { VERSION.matches(it) }
                return Name(
                    base, words.sorted(), SIZE.findAll(undated).map { it.value }.sorted().toList(),
                    numbers.map { it.removePrefix("v") }.dropLastWhile { it == "0" },
                    tag = name.substringAfter(':', "").takeIf { it.isNotEmpty() && it != "latest" },
                    date = date?.groupValues?.get(1)?.let(::dateParts),
                )
            }

            /** [text]'s year (its last two digits), month and day, as far as it names them; `001` is a build number. */
            private fun dateParts(text: String): Map<Char, String> {
                val (parts, date) = DATES.firstOrNull { (_, date) -> date.matches(text) } ?: return mapOf('b' to text)
                return parts.toList().zip(date.matchEntire(text)!!.groupValues.drop(1).map { it.takeLast(2) }).toMap()
            }
        }
    }
}
