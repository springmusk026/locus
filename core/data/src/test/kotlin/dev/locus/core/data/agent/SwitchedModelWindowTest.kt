package dev.locus.core.data.agent

import dev.locus.core.agent.Compaction
import dev.locus.core.agent.Outcome
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.data.repository.ModelChatWindowRule
import dev.locus.core.data.repository.ModelList
import dev.locus.core.llm.LlmException
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.TokenUsage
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #717: a chat on an OpenAI-compatible provider switched from its default ("big", saved at 1M) to another model
 * ("small", 128,000 in the provider's model list) is measured against the switched model's window everywhere:
 * compaction, a new chat's prompt and the failure card. A model whose window is unknown gets none, never the default's.
 */
class SwitchedModelWindowTest {
    private val compatible = ProviderConfig(
        "c", "Compatible", ApiFormat.OPENAI_CHAT, "https://api.example.com/v1", "big", contextWindow = 1_000_000, requiresKey = false,
    )
    private val settings = AppSettings(providers = listOf(compatible), defaultProviderId = "c")

    private val small = compatible.copy(model = "small")
    private val mystery = compatible.copy(model = "mystery")

    /** A graph whose directory has loaded the provider's list: "big" and "mystery" without a window, "small" at 128,000. */
    private suspend fun kotlinx.coroutines.CoroutineScope.listed(): TestGraph {
        val g = TestGraph(this, settings).apply {
            http = {
                respond(
                    """{"data":[{"id":"big"},{"id":"small","context_length":128000},{"id":"mystery"}]}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        }
        g.directory.prepare()
        withContext(Dispatchers.Default.limitedParallelism(1)) { withTimeout(10_000) { g.directory.lists.first { it["c"] is ModelList.Loaded } } }
        return g
    }

    @Test
    fun `compaction measures the switched model against its own window, and the default against the saved one`() = runTest {
        val g = backgroundScope.listed()
        assertEquals(128_000, g.directory.compactionWindow(small, settings))
        val smallSetup = compactionSetup(small, settings, modelWindow = g.directory.compactionWindow(small, settings))
        assertEquals(128_000, smallSetup.contextWindow)
        assertEquals(102_400, smallSetup.limit)
        assertTrue(Compaction.due(TokenUsage(input = 110_000, output = 300), smallSetup), "110,000 tokens overflow a 128,000 window's threshold")

        // Back on the default: the saved 1M.
        assertEquals(1_000_000, g.directory.compactionWindow(compatible, settings))
        val bigSetup = compactionSetup(compatible, settings, modelWindow = g.directory.compactionWindow(compatible, settings))
        assertEquals(1_000_000, bigSetup.contextWindow)
        assertEquals(800_000, bigSetup.limit)
        assertFalse(Compaction.due(TokenUsage(input = 110_000, output = 300), bigSetup))
    }

    @Test
    fun `a switched model whose window is unknown gets none, not the default's saved one`() = runTest {
        val g = backgroundScope.listed()
        assertNull(g.directory.compactionWindow(mystery, settings))
        assertNull(compactionSetup(mystery, settings, modelWindow = g.directory.compactionWindow(mystery, settings)).contextWindow)
        // With no window passed, compactionSetup doesn't fall back to the default's either.
        assertNull(compactionSetup(small, settings).contextWindow)
        assertEquals(1_000_000, compactionSetup(compatible, settings).contextWindow)
        assertNull(g.directory.chatModelWindow(compatible.copy(model = "unlisted"), settings))
    }

    @Test
    fun `a new chat's prompt is sized for the switched model's window`() = runTest {
        val g = backgroundScope.listed()
        val rule = ModelChatWindowRule(g.settingsRepository, g.directory)
        assertEquals(128_000, rule.contextWindow("c", "small"))
        assertEquals(1_000_000, rule.contextWindow("c", null))
        assertEquals(1_000_000, rule.contextWindow("c", "big"))
        assertNull(rule.contextWindow("c", "mystery"))
    }

    @Test
    fun `an empty chat switched to a model of unknown window doesn't keep the prompt sized for the default's saved one`() = runTest {
        // A default saved at 16,000 (the compact prompt) and a reference provider with no window at all.
        val tight = compatible.copy(id = "t", contextWindow = 16_000)
        val reference = compatible.copy(id = "ref", contextWindow = null)
        val g = TestGraph(backgroundScope, AppSettings(providers = listOf(tight, reference), defaultProviderId = "t"))
        // A long USER.md: what a small window's prompt budget cuts.
        g.home.writePersona(AgentHome.PersonaFile.USER, (1..120).joinToString("\n") { "- Fact number $it about the user, kept for the prompt." })
        val unsized = g.conversations.get(g.conversations.create("ref").id)!!.systemPrompt
        val chat = g.conversations.create("t").id
        val small = g.conversations.get(chat)!!.systemPrompt
        assertTrue(small.length < unsized.length, "the saved small window's prompt is the compact one")
        // Switched before the first message to a model nothing knows the window of: the 16,000 was the default's.
        g.conversations.setModel(chat, "t", "mystery")
        assertEquals(unsized.length, g.conversations.get(chat)!!.systemPrompt.length)
        g.conversations.setModel(chat, "t", null)
        assertEquals(small.length, g.conversations.get(chat)!!.systemPrompt.length)
    }

    @Test
    fun `the failure card and a summary measure the switched model, not the default`() = runTest {
        val g = backgroundScope.listed()
        val chat = g.conversations.create(compatible.id).id
        val error = LlmException("too long", httpStatus = 400)
        val switched = Outcome.Failed("too long", error, providerId = compatible.id, model = "small")
        assertEquals(128_000, g.runner.runFailure(chat, switched, small)?.contextWindow)
        val unknown = Outcome.Failed("too long", error, providerId = compatible.id, model = "mystery")
        assertNull(g.runner.runFailure(chat, unknown, mystery)?.contextWindow)
        val onDefault = Outcome.Failed("too long", error, providerId = compatible.id, model = compatible.model)
        assertEquals(1_000_000, g.runner.runFailure(chat, onDefault, compatible)?.contextWindow)
        assertEquals(128_000, g.directory.reportedWindow(small, settings))
    }

    /** Real time, so a wait bounded in seconds is measured on the clock the list's request runs on. */
    private suspend fun <T> realTime(block: suspend () -> T): T = withContext(Dispatchers.Default.limitedParallelism(1)) { block() }

    @Test
    fun `in a fresh process a switched model's window is found by fetching the provider's list then`() = runTest {
        val g = TestGraph(backgroundScope, settings).apply {
            http = { respond("""{"data":[{"id":"big"},{"id":"small","context_length":128000}]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        }
        // No model sheet opened: nothing listed yet.
        assertNull(g.directory.lists.value["c"])
        assertEquals(128_000, realTime { g.directory.compactionWindow(small, settings) })
        // The default needs no list: its saved window.
        assertEquals(1_000_000, realTime { g.directory.compactionWindow(compatible, settings) })
    }

    @Test
    fun `a list that fails gives no window and isn't fetched again for every step`() = runTest {
        val g = TestGraph(backgroundScope, settings).apply { http = { respond("down", HttpStatusCode.InternalServerError) } }
        assertNull(realTime { g.directory.chatModelWindow(small, settings) })
        val asked = g.requests.size
        assertTrue(asked >= 1, "the list was asked for")
        assertNull(realTime { g.directory.chatModelWindow(small, settings) })
        assertEquals(asked, g.requests.size)
    }

    @Test
    fun `a list that doesn't answer gives no window within the bound, and isn't waited for again`() = runTest {
        // On real time throughout: on the test's virtual clock the list request's own timeout would end it at once.
        val job = kotlinx.coroutines.SupervisorJob()
        val g = TestGraph(kotlinx.coroutines.CoroutineScope(Dispatchers.Default + job), settings).apply {
            http = { kotlinx.coroutines.delay(20_000); respond("""{"data":[]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        }
        val first = realTime { kotlin.time.measureTimedValue { g.directory.chatModelWindow(small, settings) } }
        assertNull(first.value)
        assertTrue(first.duration.inWholeMilliseconds in 2_500..6_000, "waited ${first.duration}")
        val second = realTime { kotlin.time.measureTimedValue { g.directory.chatModelWindow(small, settings) } }
        assertNull(second.value)
        assertTrue(second.duration.inWholeMilliseconds < 1_000, "waited again: ${second.duration}")
        job.cancel()
    }

    @Test
    fun `an on-device chat switched to an imported model measures that model's context, not the default's saved one`() = runTest {
        val phone = compatible.copy(id = "phone", name = "On this phone", format = ApiFormat.ON_DEVICE, baseUrl = "", model = "gemma", contextWindow = 16_384)
        val onDevice = AppSettings(providers = listOf(phone), defaultProviderId = "phone")
        val root = kotlin.io.path.createTempDirectory("switched-window").toFile()
        java.io.File(root, "files/gguf").apply { mkdirs() }.resolve("models.json")
            .writeText("""[{"id":"gguf:tiny","name":"Tiny","fileName":"tiny.gguf","sizeBytes":1000,"contextTokens":4096}]""")
        val g = TestGraph(backgroundScope, onDevice, root = root)
        val tiny = phone.copy(model = "gguf:tiny")
        assertEquals(4_096, g.directory.compactionWindow(tiny, onDevice))
        assertEquals(4_096, g.directory.reportedWindow(tiny, onDevice))
        assertEquals(4_096, compactionSetup(tiny, onDevice, modelWindow = g.directory.compactionWindow(tiny, onDevice)).contextWindow)
        // On the default, its saved window.
        assertEquals(16_384, g.directory.compactionWindow(phone, onDevice))
        assertEquals(16_384, g.directory.reportedWindow(phone, onDevice))
        root.deleteRecursively()
    }
}
