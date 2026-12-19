package dev.locus.core.model

/**
 * How a model is named wherever a person reads it: the composer's model pill, Home's ready line, task
 * receipts, the "What was sent" and failure details sheets and Settings rows. One formatter ([display]), so
 * no screen shows `gguf:qwen3.5-0.8b-q4_k_m` while another shows "Qwen3.5 0.8B", or `claude-opus-5-5` where
 * the model sheet says "Claude Opus 5.5". [short] stays the plain id for logs, exports and stored text.
 *
 * Diagnostic sheets keep the exact id in a row of its own ([idIfDifferent]): a bug report needs it.
 *
 * ### How [display] humanises an id
 * The name the provider's list or the models.dev catalogue gives the model wins. Without one, [short] is
 * split on `-`, `_` and spaces, and each part is written by these rules:
 * - A run of 1–2 digit whole numbers is one version: `5-5` is "5.5", `3-1` is "3.1". A `v` part may start
 *   it (`v3-2` is "V3.2"). Longer numbers (dates, `0613`, `001`) are never joined, and a part that already
 *   holds a dot ("5.2", "qwen3.5") is left alone.
 * - A size is upper-case: `70b` "70B", `8x7b` "8x7B", `e2b` "E2B", `32k` "32K".
 * - `gpt` is "GPT" and joins a following version without a space, as OpenAI writes it: `gpt-5-2` and
 *   `gpt-5.2` are "GPT-5.2", `gpt-4o-mini` is "GPT-4o Mini". `gpt-oss` is "GPT OSS".
 * - The o-series keeps its lower-case "o" and joins a following `mini` or `pro`: `o3-mini` is "o3-mini".
 * - Brand casing: GLM, DeepSeek, OSS, VL. Every other word is title-cased ("Claude Opus", "Flash Lite").
 * - A part that already has an upper-case letter is kept as written, so a name passes through unchanged.
 * - An imported GGUF id keeps the tidied [gguf] name.
 */
object ModelNames {
    /**
     * A model id short enough to read: no vendor path or `:tag`, no date stamp
     * (`anthropic/claude-sonnet-5-5-20260301` → `claude-sonnet-5-5`). An imported GGUF model's id
     * (`gguf:qwen3.5-0.8b-q4_k_m`) gets the tidied name the on-device screens use (`Qwen3.5 0.8B`), not
     * the `gguf` before its colon.
     */
    fun short(id: String): String {
        val trimmed = id.trim()
        if (trimmed.startsWith(GGUF_MODEL_PREFIX)) {
            return gguf(trimmed.removePrefix(GGUF_MODEL_PREFIX)).ifBlank { trimmed }
        }
        val base = trimmed.substringAfterLast('/').substringBefore(':')
        return base.replace(dateStamp, "").ifBlank { base }
    }

    /**
     * The name to show for [id]: [known] (the provider list's or the catalogue's name, as the model sheet
     * shows it) when it is not blank and not just the id, else a humanised [short] (see the class notes).
     */
    fun display(id: String, known: String? = null): String =
        known?.let(::withoutVendor)?.takeIf { it.isNotEmpty() && it != id.trim() }
            ?: if (isGgufModel(id.trim())) short(id) else humanise(short(id))

    /**
     * A listed name without the vendor an aggregator puts before it ("Anthropic: Claude Opus 5.5" from
     * OpenRouter is "Claude Opus 5.5"): the provider's logo and the sheet already say whose model it is.
     */
    private fun withoutVendor(name: String): String {
        val trimmed = name.trim()
        val rest = trimmed.substringAfter(": ", "").trim()
        return if (trimmed.indexOf(": ") in 1..VENDOR_MAX && rest.isNotEmpty()) rest else trimmed
    }

    /**
     * [id] itself when it reads differently from what is [shown] (by default [short]; pass the [display] name
     * where that is what the screen shows), for a details row next to the name; null when they
     * match. A hosted id ("anthropic/claude-sonnet-5-5-20260301") is what its provider's docs use. An
     * imported GGUF id is a local file slug nobody needs to read, and screens never show a `gguf:` key
     * (the render guard's raw-identifier rule), so it's only shown with [forReport]: a copied bug report.
     */
    fun idIfDifferent(id: String, forReport: Boolean = false, shown: String = short(id)): String? =
        id.trim().takeIf { it.isNotEmpty() && it != shown && (forReport || !isGgufModel(it)) }

    /**
     * A GGUF model's name from its header's `general.name` or its file name: separators become spaces
     * and a trailing quantisation is dropped, since the quant is shown on its own
     * ("Qwen3.5-0.8B-Q4_K_M" becomes "Qwen3.5 0.8B").
     */
    fun gguf(raw: String): String {
        var stem = raw.trim().substringAfterLast('/').removeSuffix(".gguf").removeSuffix(".GGUF")
        quantInFileName(stem)?.let { quant ->
            stem = stem.replace(Regex("""[-_.]${Regex.escape(quant)}$""", RegexOption.IGNORE_CASE), "")
        }
        if (' ' in stem.trim()) return stem.trim()
        val spaced = stem.replace(Regex("[-_]+"), " ").replace(Regex("""\s+"""), " ").trim()
            // A size reads the same in every name: "1b" and "e2b" as "1B" and "E2B".
            .split(' ').joinToString(" ") { w -> if (size.matches(w)) w.uppercase() else w }
        return spaced.replaceFirstChar { it.uppercaseChar() }.ifEmpty { raw }
    }

    /** The quantisation named in a file name ("qwen2.5-1.5b-instruct-q4_k_m.gguf" → "Q4_K_M"), or null. */
    fun quantInFileName(name: String): String? =
        quantInName.findAll(name.removeSuffix(".gguf")).lastOrNull()?.groupValues?.get(1)?.uppercase()

    /** [short] read as words, by the rules in the class notes. */
    private fun humanise(short: String): String {
        val parts = short.split(separators).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return short
        val words = ArrayList<String>()
        var i = 0
        while (i < parts.size) {
            val run = versionRun(parts, i)
            words += if (run > 1) parts.subList(i, i + run).joinToString(".").replaceFirstChar { it.uppercaseChar() } else word(parts[i])
            i += run
        }
        return joinBrands(words).joinToString(" ")
    }

    /** How many parts from [from] form one version ("5", "5" → 2); 1 when it isn't a run of whole numbers. */
    private fun versionRun(parts: List<String>, from: Int): Int {
        if (!versionPart.matches(parts[from])) return 1
        var end = from + 1
        while (end < parts.size && wholeNumber.matches(parts[end])) end++
        return end - from
    }

    /** One part that isn't a version: a size, a brand or a word. */
    private fun word(part: String): String = when {
        part.any { it.isUpperCase() } -> part
        sizeWord.matches(part) -> part.uppercase().replace("X", "x")
        part in brands -> brands.getValue(part)
        part[0].isLetter() && !oSeries.matches(part) -> part.replaceFirstChar { it.uppercaseChar() }
        else -> part
    }

    /** "GPT" takes a following version ("GPT-5.2"); an o-series name takes "mini"/"pro" ("o3-mini"). */
    private fun joinBrands(words: List<String>): List<String> {
        val out = ArrayList<String>()
        for (w in words) {
            val prev = out.lastOrNull()
            when {
                prev == "GPT" && w[0].isDigit() -> out[out.lastIndex] = "GPT-$w"
                prev != null && oSeries.matches(prev) && w.lowercase() in oSuffixes -> out[out.lastIndex] = "$prev-${w.lowercase()}"
                else -> out += w
            }
        }
        return out
    }

    private const val VENDOR_MAX = 24
    private val separators = Regex("""[-_\s]+""")
    private val versionPart = Regex("""(?i)v?\d{1,2}""")
    private val wholeNumber = Regex("""\d{1,2}""")
    private val sizeWord = Regex("""(?i)((e|a)?\d+(\.\d+)?|\d+x\d+(\.\d+)?)[bmk]""")
    private val oSeries = Regex("""o\d+""")
    private val oSuffixes = setOf("mini", "pro")
    private val brands = mapOf("gpt" to "GPT", "glm" to "GLM", "deepseek" to "DeepSeek", "oss" to "OSS", "vl" to "VL", "it" to "IT")
    private val dateStamp = Regex("""[-_@]?(20\d{2}-?\d{2}-?\d{2}|latest)$""")
    private val size = Regex("""(?i)(e|a)?\d+(\.\d+)?[bm]""")
    private val quantInName = Regex("""(?i)(?:^|[-_.])((?:IQ|Q|TQ)\d(?:_[0-9A-Z]{1,3}){0,2}|BF16|F16|F32|MXFP4(?:_MOE)?)(?=[-_.]|$)""")
}
