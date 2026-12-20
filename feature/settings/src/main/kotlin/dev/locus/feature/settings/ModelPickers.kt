package dev.locus.feature.settings

import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.AzureOpenAi
import dev.locus.core.model.ProviderConfig

/**
 * The models a saved provider's model picker offers (the backup models' and the helper model's): its list ([list]),
 * except on Azure OpenAI, whose list names base models, not the deployments a request needs (#670). There it's the
 * saved deployment alone, as in the chat's model sheet.
 */
internal fun loadPickerModels(
    provider: ProviderConfig,
    list: (ProviderConfig, String?, (Result<List<RemoteModel>>) -> Unit) -> Unit,
    onResult: (Result<List<RemoteModel>>) -> Unit,
) {
    if (AzureOpenAi.matches(provider)) {
        onResult(Result.success(listOfNotNull(provider.model.takeIf { it.isNotBlank() }?.let(::RemoteModel))))
    } else {
        list(provider, null, onResult)
    }
}

/**
 * The editor's context-window field after the model field changed from [oldModel] to [newModel]: a picked model's
 * [listed] window; else, once the id is different, empty, since a window typed or picked for one model isn't the
 * next one's (as in onboarding). The same id keeps [current].
 */
internal fun windowAfterModel(current: String, oldModel: String, newModel: String, listed: Int?): String = when {
    listed != null -> listed.toString()
    newModel != oldModel -> ""
    else -> current
}
