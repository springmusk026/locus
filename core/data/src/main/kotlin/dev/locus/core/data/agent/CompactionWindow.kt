package dev.locus.core.data.agent

import dev.locus.core.data.repository.ModelDirectory
import dev.locus.core.data.repository.ModelList
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.PlatformContextWindow
import dev.locus.core.model.ProviderConfig
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How long [chatModelWindow] waits for a provider's model list it had to fetch (a run in a fresh process, before any
 * model sheet opened): long enough for a list that answers, short enough not to hold a run up when it doesn't.
 */
private const val LIST_WAIT_MS = 3_000L

/** The saved provider [provider] is (same id, address and format), or null. */
private fun AppSettings.saved(provider: ProviderConfig): ProviderConfig? =
    providers.firstOrNull { it.id == provider.id && it.baseUrl == provider.baseUrl && it.format == provider.format }

/**
 * [provider] on the default model it is saved with in [settings]: a chat's provider has its model swapped in and the
 * saved window kept, so the saved provider says which model that window is for. When it isn't saved (a provider built
 * in a test), [provider] without a window: nothing says which model its window was for, so none is assumed.
 */
internal fun AppSettings.savedProvider(provider: ProviderConfig): ProviderConfig {
    val saved = saved(provider) ?: return provider.copy(contextWindow = null)
    return if (saved.model == provider.model) provider else provider.copy(model = saved.model)
}

/**
 * The window [provider]'s model runs in, by the rule the chat screen's meter uses ([PlatformContextWindow.forModel]):
 * the saved window only while the chat runs the provider's default model, else the model's own (#671, #717): on
 * Bedrock and Vertex its documented one, on Azure OpenAI the catalogue's for the deployment's name or the platform's
 * smallest, on any other provider what its model list or the catalogue know. Null when unknown. [provider] is the
 * chat's (its model swapped in, the saved window kept), so the provider as saved comes from [settings].
 *
 * A switched model whose window is known only from the provider's list, in a process where that list was never
 * fetched (a scheduled or remote run after a restart), gets the list fetched and waited for, at most [LIST_WAIT_MS]
 * ([awaitList]). Offline or failing, the window stays null.
 */
internal suspend fun ModelDirectory.chatModelWindow(provider: ProviderConfig, settings: AppSettings): Int? {
    val base = settings.savedProvider(provider)
    // Asked of the saved provider, so its saved window counts for its default model only.
    val window = PlatformContextWindow.forModel(base, provider.model, capabilities(base, provider.model).contextWindow)
    if (window != null || provider.model == base.model || !awaitList(base, settings)) return window
    return PlatformContextWindow.forModel(base, provider.model, capabilities(base, provider.model).contextWindow)
}

/**
 * Fetches [provider]'s model list when this process has none for it yet, with the model sheet's loading
 * ([ModelDirectory.reload]), and waits at most [LIST_WAIT_MS] for it. True when it ended loaded. A list already
 * loaded, loading or failed isn't fetched again here, so a run whose provider is offline waits once, not every step.
 * Never on device, and never for a provider that isn't saved.
 */
private suspend fun ModelDirectory.awaitList(provider: ProviderConfig, settings: AppSettings): Boolean {
    if (provider.format == ApiFormat.ON_DEVICE || settings.saved(provider) == null || provider.id in lists.value) return false
    reload(provider.id)
    val ended = withTimeoutOrNull(LIST_WAIT_MS) { lists.first { it[provider.id] is ModelList.Loaded || it[provider.id] is ModelList.Failed } }
    return ended?.get(provider.id) is ModelList.Loaded
}

/**
 * [compactionSetup]'s `modelWindow`: an on-device model's own context (a switched GGUF model's, not the default's saved
 * window), else [chatModelWindow].
 */
internal suspend fun ModelDirectory.compactionWindow(provider: ProviderConfig, settings: AppSettings): Int? =
    if (provider.format == ApiFormat.ON_DEVICE) onDeviceWindow(provider, settings) else chatModelWindow(provider, settings)

/**
 * The window a summary keeps the user's words for and the failure card shows: on device the model's own when known,
 * else the saved one on the default model only; else [chatModelWindow].
 */
internal suspend fun ModelDirectory.reportedWindow(provider: ProviderConfig, settings: AppSettings): Int? =
    if (provider.format != ApiFormat.ON_DEVICE) {
        chatModelWindow(provider, settings)
    } else {
        onDeviceWindow(provider, settings) ?: provider.contextWindow?.takeIf { provider.model == settings.saved(provider)?.model }
    }

/**
 * An on-device model's window, asked of the saved provider so its saved window counts for its default model only
 * (the capabilities' `configuredContext`) and a switched model gets its own listed context.
 */
private suspend fun ModelDirectory.onDeviceWindow(provider: ProviderConfig, settings: AppSettings): Int? =
    capabilities(settings.savedProvider(provider), provider.model).contextWindow?.takeIf { it > 0 }
