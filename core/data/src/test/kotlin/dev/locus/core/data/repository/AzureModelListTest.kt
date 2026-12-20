package dev.locus.core.data.repository

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.PickerModels
import dev.locus.core.model.ProviderConfig
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Azure OpenAI's `GET /models` names base models, not the deployments a request's `model` must be (#670): the model
 * sheet, "your models" and the backup choices offer the saved deployment only, and the list isn't fetched.
 */
class AzureModelListTest {
    private val azure = ProviderConfig("az", "Azure OpenAI", ApiFormat.OPENAI_CHAT, "https://my-res.openai.azure.com/openai/v1", "prod-chat", requiresKey = false)
    private val other = ProviderConfig("o", "Other", ApiFormat.OPENAI_CHAT, "https://other.test/v1", "gpt-5", requiresKey = false)

    private suspend fun <T> waiting(block: suspend () -> T): T =
        withContext(Dispatchers.Default.limitedParallelism(1)) { withTimeout(10_000) { block() } }

    @Test
    fun `an Azure provider lists only its saved deployment and its model list isn't asked`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(providers = listOf(azure, other))).apply {
            http = {
                respond("""{"data":[{"id":"gpt-4o-2024-11-20"},{"id":"gpt-4.1"}]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        g.directory.prepare()
        val lists = waiting { g.directory.lists.first { m -> listOf("az", "o").all { m[it] is ModelList.Loaded } } }

        assertEquals(emptyList(), (lists.getValue("az") as ModelList.Loaded).ids)
        assertTrue(g.requests.none { it.url.host.endsWith("azure.com") }, "no request to Azure's model list: ${g.requests.map { it.url }}")
        // Other providers still list theirs.
        assertEquals(listOf("gpt-4.1", "gpt-4o-2024-11-20"), (lists.getValue("o") as ModelList.Loaded).ids)

        // "Your models" isn't seeded with base models either: an empty list is a short one, shown whole (the default alone).
        assertTrue(PickerModels.view(g.settingsRepository.current(), azure, emptyList()).all)
        assertTrue("az" !in g.settingsRepository.current().pickerModels)
    }

    @Test
    fun `providers at other Azure-host addresses still list their models`() = runTest {
        // Foundry's inference path and a Claude-format Foundry address: not Azure OpenAI deployments.
        val foundry = ProviderConfig("f", "Foundry", ApiFormat.OPENAI_CHAT, "https://my-res.services.ai.azure.com/models", "mistral-large", requiresKey = false)
        val claude = ProviderConfig("c", "Claude on Foundry", ApiFormat.ANTHROPIC_MESSAGES, "https://my-res.services.ai.azure.com/anthropic", "claude-opus-5-5", requiresKey = false)
        val g = TestGraph(backgroundScope, AppSettings(providers = listOf(foundry, claude))).apply {
            http = { respond("""{"data":[{"id":"model-a"},{"id":"model-b"}]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        }
        g.directory.prepare()
        val lists = waiting { g.directory.lists.first { m -> listOf("f", "c").all { m[it] is ModelList.Loaded } } }
        assertEquals(listOf("model-a", "model-b"), (lists.getValue("f") as ModelList.Loaded).ids)
        assertEquals(listOf("model-a", "model-b"), (lists.getValue("c") as ModelList.Loaded).ids)
        assertTrue(g.requests.any { it.url.encodedPath == "/models/models" }, g.requests.map { it.url }.toString())
    }
}
