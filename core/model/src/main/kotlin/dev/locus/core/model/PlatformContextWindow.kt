package dev.locus.core.model

/**
 * The context window to assume for a chat on a cloud platform whose provider has none saved (#671), so it compacts
 * before it overflows and the header's meter and `/context` show how full it is. Resolved when it's needed, never
 * stored: a window the user saves still wins.
 *
 * - Claude on Bedrock or Vertex ([AnthropicCloud]): the model's documented window, else 200,000
 *   ([AnthropicCloud.contextWindow]).
 * - Azure OpenAI ([AzureOpenAi.matches]): the model's deployment can have any name, so [known] (what the catalogue or the
 *   built-in rules know of a deployment named after its base model) when there is one, else [AZURE_FALLBACK].
 * - Any other provider, other addresses on Azure hosts included: null, as before (the window stays unknown until the
 *   user sets it).
 *
 * [forModel] is the one rule for a chat on such a platform: the header's meter, `/context`, compaction, summaries and the
 * failure card all use it.
 */
object PlatformContextWindow {
    /**
     * The smallest Context Window among Azure OpenAI's current chat models (gpt-chat-latest, 128,000) in Microsoft's
     * list of models sold directly by Azure
     * (https://learn.microsoft.com/en-us/azure/foundry/foundry-models/concepts/models-sold-directly-by-azure), read
     * 2026-12-20: a deployment of any of them fits it.
     */
    const val AZURE_FALLBACK = 128_000

    /** The platform window of [model] on a provider of [format] at [baseUrl], ignoring any saved window; null elsewhere. */
    fun of(format: ApiFormat, baseUrl: String, model: String, known: Int? = null): Int? = when {
        isClaudeCloud(format, baseUrl) -> AnthropicCloud.contextWindow(model)
        AzureOpenAi.matches(format, baseUrl) -> known?.takeIf { it > 0 } ?: AZURE_FALLBACK
        else -> null
    }

    /** Whether [of] resolves a window for a provider of [format] at [baseUrl]. */
    fun resolves(format: ApiFormat, baseUrl: String): Boolean = isClaudeCloud(format, baseUrl) || AzureOpenAi.matches(format, baseUrl)

    /**
     * The window a chat on [base] (the provider as saved) running [model] is measured against: the saved window when
     * [model] is the provider's default, which is what it was saved for; else [model]'s own ([of]). A chat switched from
     * a 1M Opus default to Claude Haiku 4.5 gets 200,000, not the default's saved 1M.
     */
    fun forModel(base: ProviderConfig, model: String, known: Int? = null): Int? =
        base.contextWindow?.takeIf { model == base.model } ?: of(base.format, base.baseUrl, model, known)

    private fun isClaudeCloud(format: ApiFormat, baseUrl: String) = format == ApiFormat.ANTHROPIC_MESSAGES && AnthropicCloud.parse(baseUrl) != null
}
