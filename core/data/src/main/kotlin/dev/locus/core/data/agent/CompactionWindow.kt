package dev.locus.core.data.agent

import dev.locus.core.data.repository.ModelDirectory
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AzureEndpoint
import dev.locus.core.model.ProviderConfig

/**
 * [provider]'s model's own window, for compaction ([compactionSetup]'s `modelWindow`): an on-device model's context, or
 * what the catalogue and the built-in rules know of an Azure deployment's name (one named after its base model, #671).
 * Null for every other provider, whose saved window is used.
 */
internal suspend fun ModelDirectory.compactionWindow(provider: ProviderConfig): Int? =
    if (provider.format == ApiFormat.ON_DEVICE || AzureEndpoint.isAzure(provider.baseUrl)) capabilities(provider, provider.model).contextWindow else null
