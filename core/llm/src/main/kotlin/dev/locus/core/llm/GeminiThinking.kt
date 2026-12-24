package dev.locus.core.llm

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Gemini's `generationConfig.thinkingConfig` for a model and a saved effort, from the thinking guide
 * (https://aistudio.google.com/docs/thinking.md?generate-content=true, read 2026-12-18):
 *
 * - Gemini 4 and 3 take `thinkingLevel`, each model its own set of levels (the guide's table, [LEVELS]). On
 *   Gemini 4 `thinkingBudget` is deprecated, and "sending `thinkingBudget` and `thinkingLevel` together returns
 *   a `400` error", so only one of the two is ever sent.
 * - Gemini 2.5 "don't support `thinkingLevel`; use `thinkingBudget` instead". The guide's budget table lists 2.5
 *   Flash-Lite (and its previews), Robotics-ER 1.6 Preview and the 2.5 Flash Live native audio preview, each taking
 *   0 to turn thinking off and at most 24,576 tokens ([BUDGET_MODELS]). `gemini-2.5-pro` and `gemini-2.5-flash` are
 *   retired: "API requests to `gemini-2.5-pro` automatically route to its replacement, `gemini-3.8-flash`" (and
 *   `gemini-2.5-flash` to `gemini-3.5-flash-lite`), whose migration notes list "`thinking_level` replacing `thinking_budget`" (models
 *   page, https://aistudio.google.com/docs/models/gemini-2.5-pro). They get their replacement's levels, so effort
 *   off on 2.5 Pro is 3.8 Flash's lowest level, never a budget of 0 that a model which can't stop thinking refuses.
 * - `includeThoughts: true` returns thought summaries as parts with `thought: true`, shown as reasoning.
 *
 * A blank effort sends no level or budget, so the model's own default applies.
 */
internal object GeminiThinking {
    /** The levels from least to most thinking. */
    private val ORDER = listOf("minimal", "low", "medium", "high", "xhigh")

    private val ALL_BUT_XHIGH = listOf("minimal", "low", "medium", "high")
    private val LOW_TO_HIGH = listOf("low", "medium", "high")
    private val LOW_TO_XHIGH = listOf("low", "medium", "high", "xhigh")

    /**
     * Levels each model takes, by id prefix; a more specific id comes before one it starts with. Gemini Helium takes
     * all five (https://aistudio.google.com/docs/whats-new-gemini-helium, read 2026-12-22).
     */
    private val LEVELS: List<Pair<String, List<String>>> = listOf(
        "gemini-helium" to ORDER,
        "gemini-4-carbon" to LOW_TO_HIGH,
        "gemini-4-neon" to LOW_TO_XHIGH,
        "gemini-4-hydrogen" to LOW_TO_XHIGH,
        "gemini-3.8-flash" to LOW_TO_HIGH,
        "gemini-3.6-flash" to ALL_BUT_XHIGH,
        "gemini-3.5-flash-lite" to ALL_BUT_XHIGH,
        "gemini-3.1-pro-preview" to LOW_TO_HIGH,
        "gemini-3.1-flash-lite-image" to listOf("minimal", "high"),
        "gemini-3.1-flash-lite" to ALL_BUT_XHIGH,
        "gemini-3-flash-preview" to ALL_BUT_XHIGH,
        "gemini-3-pro-preview" to listOf("low", "high"),
        "gemini-nano-banana" to listOf("minimal", "medium", "high"),
        "gemini-robotics-er-2" to ALL_BUT_XHIGH,
        // Retired ids that route to a newer model, with that model's levels.
        "gemini-2.5-pro" to LOW_TO_HIGH,
        "gemini-2.5-flash" to ALL_BUT_XHIGH,
    )

    /** Budgets per level for [BUDGET_MODELS]; every one of them takes 0 to 24,576. */
    private val BUDGETS = mapOf("minimal" to 0, "low" to 1_024, "medium" to 8_192, "high" to 24_576, "xhigh" to 24_576)

    /** The models the guide's `thinkingBudget` table lists. */
    private val BUDGET_MODELS = Regex("""^(gemini-2\.5-flash-lite|gemini-2\.5-flash-native-audio|gemini-robotics-er-1\.6)""")

    /** [effort] as one of [ORDER], or null for none (blank, or a word Locus doesn't know). */
    private fun normalized(effort: String): String? = when (effort.trim().lowercase()) {
        "none", "minimal" -> "minimal"
        "low" -> "low"
        "medium" -> "medium"
        "high" -> "high"
        "xhigh", "max" -> "xhigh"
        else -> null
    }

    /**
     * The level sent for [effort] on [model]: the highest level the model takes that isn't above the one asked
     * for, or its lowest when every level is above it. Unlisted Gemini 3 and 4 models get low, medium or high,
     * which every listed model but one takes. Null for a blank effort.
     */
    fun level(model: String, effort: String): String? {
        val wanted = normalized(effort) ?: return null
        val id = id(model)
        return if (BUDGET_MODELS.containsMatchIn(id)) wanted else fit(id, wanted)
    }

    private fun fit(id: String, wanted: String): String {
        val levels = LEVELS.firstOrNull { (prefix, _) -> id == prefix || id.startsWith("$prefix-") }?.second ?: LOW_TO_HIGH
        val at = ORDER.indexOf(wanted)
        return levels.lastOrNull { ORDER.indexOf(it) <= at } ?: levels.first()
    }

    /**
     * The `thinkingConfig` to send, or null for none: with [thoughts], thought summaries; with [level] (from
     * [level]), a `thinkingLevel`, or on Gemini 2.5 the `thinkingBudget` for it. Thinking counts toward the output
     * limit ("including thought tokens", the guide, read 2026-12-24), so a budget takes at most half of
     * [longestReply], the user's own limit, and the answer has the rest.
     */
    fun config(model: String, level: String?, thoughts: Boolean, longestReply: Int? = null): JsonObject? {
        if (level == null && !thoughts) return null
        return buildJsonObject {
            if (thoughts) put("includeThoughts", true)
            if (level != null) {
                if (BUDGET_MODELS.containsMatchIn(id(model))) put("thinkingBudget", minOf(BUDGETS.getValue(level), (longestReply ?: Int.MAX_VALUE) / 2)) else put("thinkingLevel", level)
            }
        }
    }

    private fun id(model: String) = model.trim().lowercase().removePrefix("models/")
}
