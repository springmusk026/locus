package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import io.ktor.client.HttpClient

object ChatModels {
    /**
     * [bearer] supplies the token per request for providers that sign in ([ApiFormat.CHATGPT]) instead of using [apiKey].
     * [observer] is told each response's status and headers (the rate limits Usage & limits shows).
     * [attachments] reads attached files for each request (the app reads workspace files through the workspace, #597).
     */
    fun create(
        http: HttpClient,
        config: ProviderConfig,
        apiKey: String?,
        bearer: BearerSource? = null,
        observer: ResponseObserver? = null,
        attachments: AttachmentReader = AttachmentReader.NoFollow,
    ): ChatModel = when (config.format) {
        ApiFormat.ANTHROPIC_MESSAGES -> AnthropicChatModel(
            http,
            config,
            apiKey ?: throw LlmException("${config.name} needs an API key. Add one in Settings → Models."),
            observer,
            attachments,
        )
        ApiFormat.OPENAI_CHAT -> OpenAiChatModel(http, config, apiKey, observer, attachments)
        ApiFormat.OPENAI_RESPONSES -> OpenAiResponsesModel(http, config, apiKey, observer = observer, attachments = attachments)
        ApiFormat.GEMINI -> GeminiChatModel(http, config, apiKey, observer, attachments)
        ApiFormat.CHATGPT -> OpenAiResponsesModel(
            http,
            config,
            apiKey = null,
            bearer = bearer ?: throw LlmException("${config.name} isn't signed in. Continue with ChatGPT in Settings → Models."),
            observer = observer,
            attachments = attachments,
        )
        ApiFormat.ON_DEVICE -> throw LlmException("On-device models are created by the app, not over HTTP.")
    }
}
