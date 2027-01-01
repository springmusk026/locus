package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RequestFieldRules
import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonObject

object ChatModels {
    /**
     * [bearer] supplies the token per request for providers that sign in ([ApiFormat.CHATGPT]) instead of using [apiKey].
     * [observer] is told each response's status and headers (the rate limits Usage & limits shows).
     * [attachments] reads attached files for each request (the app reads workspace files through the workspace, #597).
     * [fields] are the ones the user added to this provider's requests (#898), checked with
     * [dev.locus.core.model.RequestFields.check]; a ChatGPT sign-in takes none.
     */
    fun create(
        http: HttpClient,
        config: ProviderConfig,
        apiKey: String?,
        bearer: BearerSource? = null,
        observer: ResponseObserver? = null,
        attachments: AttachmentReader = AttachmentReader.NoFollow,
        fields: JsonObject = NO_FIELDS,
    ): ChatModel {
        val added = fields.takeIf { RequestFieldRules.supports(config.format) } ?: NO_FIELDS
        val model: ChatModel = when (config.format) {
            ApiFormat.ANTHROPIC_MESSAGES -> AnthropicChatModel(
                http,
                config,
                required(apiKey, "${config.name} needs an API key. Add one in Settings → Models and network."),
                observer,
                attachments,
                added,
            )
            ApiFormat.OPENAI_CHAT -> OpenAiChatModel(http, config, apiKey, observer, attachments, added)
            ApiFormat.OPENAI_RESPONSES -> OpenAiResponsesModel(http, config, apiKey, observer = observer, attachments = attachments, fields = added)
            ApiFormat.GEMINI -> GeminiChatModel(http, config, apiKey, observer, attachments, added)
            ApiFormat.CHATGPT -> OpenAiResponsesModel(
                http,
                config,
                apiKey = null,
                bearer = required(bearer, "${config.name} isn't signed in. Continue with ChatGPT in Settings → Models and network."),
                observer = observer,
                attachments = attachments,
            )
            ApiFormat.ON_DEVICE -> throw LlmException("On-device models are created by the app, not over HTTP.")
        }
        val listening = RecordingsChatModel(model, config, attachments)
        return if (added.isEmpty()) listening else AddedFieldsChatModel(listening, config.name, added)
    }

    /** The [credential] a provider can't be asked without, or [missing] as the error. */
    private fun <T : Any> required(credential: T?, missing: String): T = credential ?: throw LlmException(missing)
}
