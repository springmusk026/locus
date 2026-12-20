package dev.locus.feature.chat

import dev.locus.core.data.repository.ModelList
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.model.PlatformContextWindow
import dev.locus.core.model.ProviderConfig

/**
 * The window the header's meter and the context sheet (`/context`) measure the chat against: the provider's saved
 * window for its default model. A chat-chosen model's saved window isn't known, so none is shown for it, except on
 * Bedrock, Vertex and Azure, where the window compaction uses is shown (#671, [PlatformContextWindow]): a Claude model's
 * documented one, or on Azure what the catalogue and the built-in rules know of the deployment's name, else the
 * platform's smallest.
 */
internal fun chatWindow(provider: ProviderConfig?, model: String, lists: Map<String, ModelList>, catalog: ModelCatalogIndex?): Int? {
    if (provider == null || model.isBlank()) return null
    val saved = provider.contextWindow?.takeIf { model == provider.model }
    return saved ?: PlatformContextWindow.of(provider.baseUrl, model, known = capabilitiesOf(chatProvider(provider), model, lists, catalog).contextWindow)
}
