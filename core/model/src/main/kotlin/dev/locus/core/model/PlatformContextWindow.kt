package dev.locus.core.model

/**
 * The context window to assume for a chat on a cloud platform whose provider has none saved (#671), so it compacts
 * before it overflows and the header's meter and `/context` show how full it is. Resolved when it's needed, never
 * stored: a window the user saves still wins.
 *
 * - Claude on Bedrock or Vertex ([AnthropicCloud]): the model's documented window, else 200,000
 *   ([AnthropicCloud.contextWindow]).
 * - Azure OpenAI ([AzureEndpoint.isAzure]): the model's deployment can have any name, so [known] (what the catalogue or the
 *   built-in rules know of a deployment named after its base model) when there is one, else [AZURE_FALLBACK].
 * - Any other host: null, as before (the window stays unknown until the user sets it).
 */
object PlatformContextWindow {
    /**
     * The smallest Context Window among Azure OpenAI's current chat models (gpt-chat-latest, 128,000) in Microsoft's
     * list of models sold directly by Azure
     * (https://learn.microsoft.com/en-us/azure/foundry/foundry-models/concepts/models-sold-directly-by-azure), read
     * 2026-12-20: a deployment of any of them fits it.
     */
    const val AZURE_FALLBACK = 128_000

    fun of(baseUrl: String, model: String, known: Int? = null): Int? = when {
        AnthropicCloud.parse(baseUrl) != null -> AnthropicCloud.contextWindow(model)
        AzureEndpoint.isAzure(baseUrl) -> known?.takeIf { it > 0 } ?: AZURE_FALLBACK
        else -> null
    }
}
