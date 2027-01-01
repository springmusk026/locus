package dev.locus.core.model

/**
 * Fast mode (#901, docs/design/cost.md, "Fast mode"): the same model, answering faster for a higher price, which Anthropic
 * and OpenAI sell on their own APIs. Off unless the user turns it on for a provider ([ProviderConfig.fast]).
 *
 * The models and what they cost in fast mode next to the standard price, from
 * https://platform.claude.com/docs/en/build-with-claude/fast-mode and https://openai.com/api-priority-processing/, read
 * 2027-01-01. Every price of a model goes up by the same factor, the cache's too. For the setting's text: what a request cost is
 * priced by what its reply says it ran on ([RequestCost]). Left out: Claude Opus 5.6, which has it
 * only on Google Cloud; Claude Opus 5, which needs an agreement with Anthropic; and models that are about to be switched off
 * ([ModelRetirements]).
 */
object FastMode {
    private const val TWICE = 2.0
    private const val GPT_5_5 = 2.5

    private val ANTHROPIC = listOf("claude-fable-5-2", "claude-mythos-5-2", "claude-opus-5-5").associateWith { TWICE }

    private val OPENAI = listOf(
        "gpt-6.3-astra", "gpt-6.2-astra", "gpt-6.2-sol", "gpt-6.1-sol", "gpt-6.1-terra", "gpt-6-astra", "gpt-6-sol", "gpt-6-luna",
        "gpt-5.6", "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna", "gpt-5.4", "gpt-5.4-mini", "gpt-5.2", "gpt-5.1",
    ).associateWith { TWICE } + ("gpt-5.5" to GPT_5_5)

    /** A snapshot's date at the end of an id: `-2026-04-23` or `-20260423`. */
    private val DATE = Regex("""-\d{4}-?\d{2}-?\d{2}$""")

    /** Whether a provider's API has fast mode for any of its models: Anthropic's and OpenAI's own, not a gateway or a cloud. */
    fun offered(format: ApiFormat, baseUrl: String): Boolean = models(format, baseUrl).isNotEmpty()

    /** How many times its standard price [model] costs in fast mode at this provider, or null when it has none there. */
    fun factor(format: ApiFormat, baseUrl: String, model: String): Double? =
        model.trim().lowercase().let { id -> models(format, baseUrl).let { it[id] ?: it[id.replace(DATE, "")] } }

    /**
     * Whether requests of [config] ask for fast mode. Not a side job's (a title, a summary: an output limit of its own):
     * nobody waits for those.
     */
    fun asked(config: ProviderConfig): Boolean =
        config.fast && config.maxOutputTokens == ProviderConfig.DEFAULT_OUTPUT_TOKENS && factor(config.format, config.baseUrl, config.model) != null

    /** [settings] with fast mode off for every provider. */
    fun without(settings: AppSettings): AppSettings = settings.copy(providers = settings.providers.map { it.copy(fast = false) })

    private fun models(format: ApiFormat, baseUrl: String): Map<String, Double> {
        val base = baseUrl.trim().trimEnd('/').lowercase()
        return when (format) {
            ApiFormat.ANTHROPIC_MESSAGES -> ANTHROPIC.takeIf { base == "https://api.anthropic.com" }
            ApiFormat.OPENAI_RESPONSES, ApiFormat.OPENAI_CHAT -> OPENAI.takeIf { base == "https://api.openai.com/v1" }
            else -> null
        }.orEmpty()
    }
}
