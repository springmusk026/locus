package dev.locus.core.model

/**
 * Whether the model a reply names is another one than the request asked for (docs/design/cost.md, "The model that
 * answered"). Providers name the exact version that ran, so a dated snapshot or an alias's target is the same model:
 * saying "answered by" there would mark ordinary chats.
 */
object ServedModel {
    /** Aliases whose target can't be told from its name. `gpt-5.6`: "The `gpt-5.6` alias routes requests to GPT-5.6 Sol" (https://developers.openai.com/api/docs/models/gpt-5.6, read 2026-12-27). */
    private val ALIASES = mapOf("gpt-5.6" to "gpt-5.6-sol")

    /** A snapshot date at the end: `-2025-08-07`, `-20250929`, `-11-2025`, `-0709` or `-2411`; or Google's `-001`. */
    private val DATE = Regex("""[-_@.](20\d{2}-?[01]\d-?[0-3]\d|[01]\d-20\d{2}|(?:0[1-9]|1[0-2])[0-3]\d|2[3-9](?:0[1-9]|1[0-2])|00\d)$""")

    /** Release stages, which come and go while the model stays the same. */
    private val STAGES = setOf("latest", "preview", "exp", "experimental")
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
        return versions && a.words == b.words && agree(a.tag, b.tag) && agree(a.date, b.date)
    }

    /** Whether one side leaves it open, or both say the same ("0709" and "20250709" are one date). */
    private fun agree(a: String?, b: String?) = a == null || b == null || a.endsWith(b) || b.endsWith(a)

    /**
     * An id's parts. [words] are sorted, because OpenRouter writes `claude-sonnet-4.5` as `claude-4.5-sonnet` in a
     * dated id; [versions] keep their order, so 5.1 isn't 1.5.
     */
    private data class Name(val base: String, val words: List<String>, val versions: List<String>, val tag: String?, val date: String?) {
        val all get() = SEPARATORS.split(base)

        companion object {
            fun of(id: String): Name {
                // Without the vendor or `models/` before it, and with OpenRouter's or Ollama's `:variant` apart.
                val name = id.trim().lowercase().substringAfterLast('/')
                val base = name.substringBefore(':')
                val date = DATE.find(base)
                val parts = SEPARATORS.split(base.removeSuffix(date?.value.orEmpty())).filter { it.isNotEmpty() && it !in STAGES }
                val (numbers, words) = parts.partition { VERSION.matches(it) }
                return Name(
                    base, words.sorted(), numbers.map { it.removePrefix("v") }.dropLastWhile { it == "0" },
                    tag = name.substringAfter(':', "").takeIf { it.isNotEmpty() && it != "latest" },
                    date = date?.groupValues?.get(1)?.replace("-", ""),
                )
            }
        }
    }
}
