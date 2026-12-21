package dev.locus.core.data.agent

import dev.locus.core.data.repository.ModelDirectory
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.PlatformContextWindow
import dev.locus.core.model.ProviderConfig

/**
 * [provider] on the default model it is saved with in [settings]: a chat's provider has its model swapped in and the
 * saved window kept, so the saved provider says which model that window is for. [provider] itself when it isn't saved
 * (a provider built in a test).
 */
internal fun AppSettings.savedProvider(provider: ProviderConfig): ProviderConfig {
    val saved = providers.firstOrNull { it.id == provider.id && it.baseUrl == provider.baseUrl && it.format == provider.format }
    return if (saved == null || saved.model == provider.model) provider else provider.copy(model = saved.model)
}

/**
 * The window [provider]'s model runs in, by the rule the chat screen's meter uses ([PlatformContextWindow.forModel]):
 * the saved window only while the chat runs the provider's default model, else the model's own (#671, #717): on
 * Bedrock and Vertex its documented one, on Azure OpenAI the catalogue's for the deployment's name or the platform's
 * smallest, on any other provider what its model list, the catalogue or the built-in rules know. Null when unknown.
 * [provider] is the chat's (its model swapped in, the saved window kept), so the provider as saved comes from
 * [settings].
 */
internal suspend fun ModelDirectory.chatModelWindow(provider: ProviderConfig, settings: AppSettings): Int? {
    val base = settings.savedProvider(provider)
    // Asked of the saved provider, so its saved window counts for its default model only.
    val known = capabilities(base, provider.model).contextWindow
    return PlatformContextWindow.forModel(base, provider.model, known)
}

/** [compactionSetup]'s `modelWindow`: an on-device model's own context, else [chatModelWindow]. */
internal suspend fun ModelDirectory.compactionWindow(provider: ProviderConfig, settings: AppSettings): Int? =
    if (provider.format == ApiFormat.ON_DEVICE) capabilities(provider, provider.model).contextWindow else chatModelWindow(provider, settings)

/**
 * The window a summary keeps the user's words for and the failure card shows: on device the provider's saved one, as
 * before; else [chatModelWindow].
 */
internal suspend fun ModelDirectory.reportedWindow(provider: ProviderConfig, settings: AppSettings): Int? =
    if (provider.format == ApiFormat.ON_DEVICE) provider.contextWindow else chatModelWindow(provider, settings)
