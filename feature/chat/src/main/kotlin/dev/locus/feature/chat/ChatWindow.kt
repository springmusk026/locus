package dev.locus.feature.chat

import dev.locus.core.data.agent.RunState
import dev.locus.core.data.repository.ModelList
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.PlatformContextWindow
import dev.locus.core.model.ProviderConfig

/**
 * The window the header's meter and the context sheet (`/context`) measure the chat against, [provider] being the
 * provider as saved and [model] the one the chat runs, by the rule compaction uses ([PlatformContextWindow.forModel],
 * #671, #717): the saved window on the default model, else the model's own. That is what the provider's model list
 * and the catalogue know of it; on Bedrock and Vertex the documented one; on Azure OpenAI what is
 * known of the deployment's name, else the platform's smallest. Null when unknown: better no ring than the default's
 * window. On device, as before, only the saved window of the default model.
 */
internal fun chatWindow(provider: ProviderConfig?, model: String, lists: Map<String, ModelList>, catalog: ModelCatalogIndex?): Int? = when {
    provider == null || model.isBlank() -> null
    provider.format == ApiFormat.ON_DEVICE -> provider.contextWindow?.takeIf { model == provider.model }
    else -> PlatformContextWindow.forModel(provider, model, known = capabilitiesOf(chatProvider(provider), model, lists, catalog).contextWindow)
}

/**
 * The window the meter and the context sheet use for [run]: while it runs on a backup model, the backup's
 * ([RunState.servedWindow], null when unknown: no ring rather than the chat model's), else the chat model's ([chat],
 * by [chatWindow]). The next run starts on the chat's own model, so a finished run's backup no longer counts (#765).
 */
internal inline fun meterWindow(run: RunState, chat: () -> Int?): Int? = if (run.running && run.fellBack) run.servedWindow else chat()
