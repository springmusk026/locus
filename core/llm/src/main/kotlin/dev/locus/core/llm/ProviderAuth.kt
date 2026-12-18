package dev.locus.core.llm

import dev.locus.core.model.AzureEndpoint
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders

/**
 * How an OpenAI-style API key goes on a request (Chat Completions, Responses and their model lists). Azure OpenAI
 * and Foundry resources ([AzureEndpoint.isAzure]) take it in the `api-key` header, as the v1 API's REST examples
 * show (https://learn.microsoft.com/en-us/azure/ai-foundry/openai/api-version-lifecycle), and get no
 * `Authorization` header; every other host gets `Authorization: Bearer <key>`. A blank key sends neither, for
 * local servers that take none. ChatGPT sign-in tokens are always Bearer and don't come through here.
 */
internal object ProviderAuth {
    /** Azure's key header. */
    const val AZURE_KEY_HEADER = "api-key"

    fun apply(request: HttpRequestBuilder, baseUrl: String, apiKey: String?) {
        if (apiKey.isNullOrBlank()) return
        if (AzureEndpoint.isAzure(baseUrl)) request.header(AZURE_KEY_HEADER, apiKey) else request.header(HttpHeaders.Authorization, "Bearer $apiKey")
    }
}
