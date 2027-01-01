package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Effort
import dev.locus.core.model.GEMINI_BASE_URL
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderDraftApi
import dev.locus.core.model.ProviderPresets
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The native Gemini format wherever Locus picks by format: the factory, the model list, capabilities, presets. */
class GeminiWiringTest {
    private val native = ProviderConfig("g", "Google Gemini", ApiFormat.GEMINI, GEMINI_BASE_URL, "gemini-4-neon")
    private val compatible = ProviderConfig("o", "Gemini", ApiFormat.OPENAI_CHAT, "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-4-neon")

    @Test
    fun `the factory builds the native adapter for the native format and leaves the compatible route as it was`() {
        val http = HttpClient(MockEngine { respond("") })
        assertIs<GeminiChatModel>(assertIs<RecordingsChatModel>(ChatModels.create(http, native, "fake-gemini-key")).inner)
        assertIs<OpenAiChatModel>(assertIs<RecordingsChatModel>(ChatModels.create(http, compatible, "fake-gemini-key")).inner)
    }

    @Test
    fun `the Google Gemini preset uses the native format, and drafts keep both routes`() {
        val preset = ProviderPresets.all.single { it.name == "Google Gemini" }
        assertEquals(ApiFormat.GEMINI, preset.format)
        assertEquals("https://generativelanguage.googleapis.com/v1beta", preset.baseUrl)
        assertEquals(ApiFormat.OPENAI_CHAT, ProviderDraftApi.of("gemini")?.format, "the old id keeps its meaning")
        assertEquals(ApiFormat.GEMINI, ProviderDraftApi.of("gemini_native")?.format)
        assertEquals(GEMINI_BASE_URL, ProviderDraftApi.GEMINI_NATIVE.defaultBaseUrl)
    }

    @Test
    fun `the native model list uses the key header, drops the models prefix and non-chat models, and reads limits`() = runTest {
        val seen = mutableListOf<HttpRequestData>()
        val pages = listOf(
            """{"models":[{"name":"models/gemini-4-neon","displayName":"Gemini 4 Neon","inputTokenLimit":1048576,"outputTokenLimit":65536,"thinking":true,""" +
                """"supportedGenerationMethods":["generateContent","countTokens"]},{"name":"models/text-embedding-005","supportedGenerationMethods":["embedContent"]}],"nextPageToken":"p2"}""",
            """{"models":[{"name":"models/gemini-2.0-flash","displayName":"Gemini 2.0 Flash","inputTokenLimit":1048576,"thinking":false,"supportedGenerationMethods":["generateContent"]},""" +
                """{"name":"models/aqa","supportedGenerationMethods":["generateAnswer"]}]}""",
        )
        val http = HttpClient(MockEngine { seen += it; respond(pages[seen.size - 1]) })
        val models = ModelLister.list(http, native, "fake-gemini-key")
        assertEquals(listOf("gemini-2.0-flash", "gemini-4-neon"), models.map { it.id })
        assertEquals(RemoteModel("gemini-4-neon", "Gemini 4 Neon", contextWindow = 1_048_576, reasoning = true), models[1])
        assertEquals(false, models[0].reasoning)
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000", seen[0].url.toString())
        assertEquals("p2", seen[1].url.parameters["pageToken"])
        seen.forEach {
            assertEquals("fake-gemini-key", it.headers["x-goog-api-key"])
            assertFalse("fake-gemini-key" in it.url.toString())
        }
    }

    @Test
    fun `capabilities, caching and effort cover the native format and Gemini 4`() {
        val caps = CapabilityRules.of(ApiFormat.GEMINI, GEMINI_BASE_URL, "gemini-4-carbon")
        assertEquals(Support.YES, caps.tools)
        assertEquals(Support.YES, caps.vision)
        assertEquals(Support.YES, caps.reasoning)
        assertEquals(CacheStyle.AUTOMATIC, caps.caching)
        assertEquals(Support.YES, CapabilityRules.of(ApiFormat.GEMINI, GEMINI_BASE_URL, "models/gemini-3.6-flash").reasoning)
        assertTrue(Effort.supports(ApiFormat.GEMINI, GEMINI_BASE_URL))
        assertEquals("xhigh", Effort.MAX.wireValue(ApiFormat.GEMINI))
        assertEquals("minimal", Effort.OFF.wireValue(ApiFormat.GEMINI))
        assertEquals(Effort.MEDIUM, Effort.modelDefault(ApiFormat.GEMINI, GEMINI_BASE_URL, "gemini-4-carbon"))
        assertEquals(Effort.HIGH, Effort.modelDefault(ApiFormat.GEMINI, GEMINI_BASE_URL, "gemini-4-neon"))
        assertEquals(Effort.OFF, Effort.modelDefault(ApiFormat.GEMINI, GEMINI_BASE_URL, "gemini-3.1-flash-lite"))
        assertNull(Effort.modelDefault(ApiFormat.GEMINI, GEMINI_BASE_URL, "gemini-2.5-flash"))
        // Neither changes effort mid-chat nor moves the system prompt.
        assertFalse(MidChatEffort.documented(ApiFormat.GEMINI, GEMINI_BASE_URL, "gemini-4-neon"))
        assertFalse(SystemPlacement.documented(ApiFormat.GEMINI, GEMINI_BASE_URL, "gemini-4-neon"))
    }

    @Test
    fun `the catalogue and helper choice find Gemini models by host for the native format too`() {
        val index = ModelCatalogIndex.parseModelsDev(
            """{"google":{"models":{"gemini-4-neon":{"tool_call":true,"cost":{"input":2,"output":12}},"gemini-4-flash":{"tool_call":true,"limit":{"context":1048576},"cost":{"input":0.3,"output":2.5}}}}}""",
        )
        assertEquals(listOf("google"), index.providersFor(GEMINI_BASE_URL, ApiFormat.GEMINI))
        assertEquals(2.0, index.lookup(GEMINI_BASE_URL, ApiFormat.GEMINI, "models/gemini-4-neon")?.price?.input)
        assertEquals("gemini-4-flash", HelperModelChoice.automatic(ApiFormat.GEMINI, GEMINI_BASE_URL, "gemini-4-neon", index))
    }
}
