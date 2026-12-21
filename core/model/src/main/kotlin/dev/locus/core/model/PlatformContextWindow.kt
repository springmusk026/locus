package dev.locus.core.model

/**
 * The context window a chat is measured against, so it compacts before it overflows and the header's meter and
 * `/context` show how full it is (#671, #717). Resolved when it's needed, never stored.
 *
 * A provider's saved window is the window of its default model only. A chat that runs another model of the same
 * provider gets that model's own window ([forModel]):
 * - Claude on Bedrock or Vertex ([AnthropicCloud]): the model's documented window, else 200,000
 *   ([AnthropicCloud.contextWindow]).
 * - Azure OpenAI ([AzureOpenAi.matches]): the model's deployment can have any name, so `known` (what the catalogue or
 *   the built-in rules know of a deployment named after its base model) when there is one, else [AZURE_FALLBACK].
 * - Any other provider, other addresses on Azure hosts included: `known`, what the provider's model list or the
 *   catalogue know of the model; else null (unknown).
 *
 * On the default model with no window saved, the model's own applies the same way: on any other provider that is
 * what the model list or the catalogue know, where before #717 the window stayed unknown.
 *
 * [forModel] is the one rule for every chat: the header's meter, `/context`, compaction, a new chat's prompt, summaries
 * and the failure card all use it.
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

    /**
     * The window a chat on [base] (the provider as saved) running [model] is measured against: the saved window when
     * [model] is the provider's default, which is what it was saved for; else [model]'s own: the platform's ([of]) on
     * Bedrock, Vertex and Azure OpenAI, [known] (what the model list or the catalogue know of [model]) on any other
     * provider. Null when that's unknown: never the default's saved window for another model. A
     * chat switched from a 1M default to a 128,000-token model gets 128,000, not the default's saved 1M. Values of 0
     * or less count as unknown.
     */
    fun forModel(base: ProviderConfig, model: String, known: Int? = null): Int? =
        base.contextWindow?.takeIf { it > 0 && model == base.model }
            ?: of(base.format, base.baseUrl, model, known)
            ?: known?.takeIf { it > 0 }

    private fun isClaudeCloud(format: ApiFormat, baseUrl: String) = format == ApiFormat.ANTHROPIC_MESSAGES && AnthropicCloud.parse(baseUrl) != null
}
