package dev.locus.core.model

/** The word-by-word part of [ModelNames.display]: how an id's parts are read, by the rules in [ModelNames]. */
internal object ModelWords {
    /** [short] read as words. */
    fun humanise(short: String): String {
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

    /** The size an Ollama tag starts with ("8b", "70b-instruct-q4_k_m" → "70b"), or null when it doesn't start with one. */
    fun leadingSize(tag: String): String? = tagSize.matchEntire(tag.trim())?.groupValues?.get(1)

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
                prev in gptNames && w[0].isDigit() -> out[out.lastIndex] = "$prev-$w"
                prev != null && oSeries.matches(prev) && w.lowercase() in oSuffixes -> out[out.lastIndex] = "$prev-${w.lowercase()}"
                else -> out += w
            }
        }
        return out
    }

    private val separators = Regex("""[-_\s]+""")
    // A version part has no leading zero, so a date's "05-20" is never "05.20".
    private val versionPart = Regex("""(?i)v?(0|[1-9]\d?)""")
    private val wholeNumber = Regex("""0|[1-9]\d?""")
    private val sizeWord = Regex("""(?i)(((e|a)?\d+(\.\d+)?|\d+x\d+(\.\d+)?)[bmk]|\d+e)""")
    private val tagSize = Regex("""(?i)(((e|a)?\d+(\.\d+)?|\d+x\d+(\.\d+)?)[bmk])(?:[-_].*)?""")
    private val oSeries = Regex("""o\d+""")
    private val oSuffixes = setOf("mini", "pro")
    private val gptNames = setOf("GPT", "ChatGPT")
    private val brands = mapOf(
        "gpt" to "GPT", "chatgpt" to "ChatGPT", "glm" to "GLM", "deepseek" to "DeepSeek", "minimax" to "MiniMax", "qwq" to "QwQ",
        "oss" to "OSS", "tts" to "TTS", "vl" to "VL", "it" to "IT",
    )
}
