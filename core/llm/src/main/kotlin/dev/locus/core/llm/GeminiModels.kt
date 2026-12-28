package dev.locus.core.llm

import dev.locus.core.model.GEMINI_BASE_URL
import dev.locus.core.model.ProviderConfig
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * Gemini's native `models.list` (https://aistudio.google.com/api-reference/models/list-models): `GET {base}/models`
 * with the key in `x-goog-api-key`, pages of `models[]` joined by `nextPageToken`. Each model's `name` is
 * `models/{id}`; `inputTokenLimit` is its context window and `thinking` "Whether the model supports thinking".
 * Only models whose `supportedGenerationMethods` include `generateContent` can chat; a model that lists no
 * methods is kept.
 */
internal object GeminiModels {
    private const val PAGE_SIZE = 1000
    private const val MAX_PAGES = 5
    private const val MAX_ERROR_BODY = 2000

    /** Google's image models by their ids (`gemini-3.1-flash-image`, `gemini-nano-banana-3`). */
    fun drawsPictures(model: String): Boolean = model.lowercase().let { it.startsWith("gemini-") && ("-image" in it || "nano-banana" in it) }

    suspend fun list(http: HttpClient, config: ProviderConfig, apiKey: String?): List<RemoteModel> {
        val base = config.baseUrl.trim().trimEnd('/').ifEmpty { GEMINI_BASE_URL }
        val all = mutableListOf<JsonObject>()
        var token: String? = null
        var pages = 0
        do {
            val response = http.get("$base/models") {
                if (!apiKey.isNullOrBlank()) header("x-goog-api-key", apiKey)
                parameter("pageSize", PAGE_SIZE)
                token?.let { parameter("pageToken", it) }
            }
            if (!response.status.isSuccess()) throw GeminiErrors.http(config.name, response.status.value, response.bodyAsText().take(MAX_ERROR_BODY), response.retryAfterMs())
            val page = LlmJson.parseToJsonElement(response.bodyAsText()) as? JsonObject ?: throw LlmException("${config.name} didn't return a model list.")
            (page["models"] as? JsonArray).orEmpty().mapNotNullTo(all) { it as? JsonObject }
            token = page.string("nextPageToken")?.takeIf { it.isNotBlank() }
            pages++
        } while (token != null && pages < MAX_PAGES)
        return all.filter(::chats).mapNotNull(::model).filterNot { ModelLister.isNonChat(it.id) }.distinctBy { it.id }.sortedBy { it.id }
    }

    private fun chats(m: JsonObject): Boolean {
        val methods = (m["supportedGenerationMethods"] as? JsonArray)?.mapNotNull { it.stringOrNull() } ?: return true
        return methods.isEmpty() || "generateContent" in methods || "streamGenerateContent" in methods
    }

    private fun model(m: JsonObject): RemoteModel? {
        val id = m.string("name")?.removePrefix("models/")?.takeIf { it.isNotBlank() } ?: return null
        return RemoteModel(
            id = id,
            displayName = m.string("displayName") ?: id,
            contextWindow = m.int("inputTokenLimit"),
            reasoning = (m["thinking"] as? JsonPrimitive)?.booleanOrNull,
        )
    }
}
