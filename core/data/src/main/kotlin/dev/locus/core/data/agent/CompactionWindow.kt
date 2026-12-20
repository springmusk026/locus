package dev.locus.core.data.agent

import dev.locus.core.data.repository.ModelDirectory
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.AzureOpenAi
import dev.locus.core.model.PlatformContextWindow
import dev.locus.core.model.ProviderConfig

/**
 * On Bedrock, Vertex and Azure OpenAI: the window [provider]'s model runs in, by the rule the chat screen's meter uses
 * ([PlatformContextWindow.forModel]): the saved window only while the chat runs the provider's default model, else the
 * model's own (#671). [provider] is the chat's (its model swapped in, the saved window kept), so the provider as saved
 * comes from [settings]. On Azure the catalogue's window for the deployment's name counts first. Null for every other
 * provider, whose saved window is used as before.
 */
internal suspend fun ModelDirectory.platformWindow(provider: ProviderConfig, settings: AppSettings): Int? {
    if (!PlatformContextWindow.resolves(provider.format, provider.baseUrl)) return null
    val base = settings.providers.firstOrNull { it.id == provider.id && it.baseUrl == provider.baseUrl && it.format == provider.format } ?: provider
    val known = if (AzureOpenAi.matches(provider)) capabilities(base, provider.model).contextWindow else null
    return PlatformContextWindow.forModel(base, provider.model, known)
}

/** [compactionSetup]'s `modelWindow`: an on-device model's own context, else [platformWindow]. */
internal suspend fun ModelDirectory.compactionWindow(provider: ProviderConfig, settings: AppSettings): Int? =
    if (provider.format == ApiFormat.ON_DEVICE) capabilities(provider, provider.model).contextWindow else platformWindow(provider, settings)
