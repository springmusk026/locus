package dev.locus.feature.chat

import dev.locus.core.data.repository.ModelList
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.model.PlatformContextWindow
import dev.locus.core.model.ProviderConfig

/**
 * The window the header's meter and the context sheet (`/context`) measure the chat against, [provider] being the
 * provider as saved and [model] the one the chat runs. A chat-chosen model's saved window isn't known, so none is shown
 * for it, except on Bedrock, Vertex and Azure OpenAI, where the rule compaction uses applies (#671,
 * [PlatformContextWindow.forModel]): the saved window on the default model, else the model's own, which on Azure is
 * what the catalogue and the built-in rules know of the deployment's name, else the platform's smallest.
 */
internal fun chatWindow(provider: ProviderConfig?, model: String, lists: Map<String, ModelList>, catalog: ModelCatalogIndex?): Int? = when {
    provider == null || model.isBlank() -> null
    !PlatformContextWindow.resolves(provider.format, provider.baseUrl) -> provider.contextWindow?.takeIf { model == provider.model }
    else -> PlatformContextWindow.forModel(provider, model, known = capabilitiesOf(chatProvider(provider), model, lists, catalog).contextWindow)
}
