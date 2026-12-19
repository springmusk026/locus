package dev.locus.feature.settings

import dev.locus.core.linux.EngineText
import dev.locus.core.llm.CheckOutcome
import dev.locus.core.llm.ConnectionProblem
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.DeviceState
import dev.locus.core.model.NetworkKind
import dev.locus.core.model.ProviderConfig
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Test connection's state machine over the real repositories, with the provider scripted (fake keys only). */
class ConnectionTestViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    private val azure = ProviderConfig("az", "Azure OpenAI", ApiFormat.OPENAI_CHAT, "https://res.openai.azure.com/openai/v1", "my-deployment")

    private val passing = listOf(
        """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"ping","arguments":"{\"echo\":\"ok\"}"}}]}}]}""",
        """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
        """{"choices":[],"usage":{"prompt_tokens":60,"completion_tokens":7,"total_tokens":67}}""",
        "[DONE]",
    ).joinToString("") { "data: $it\n\n" }

    private class Fixture(val graph: TestGraph, val vm: ConnectionTestViewModel)

    private fun TestScope.fixture(): Fixture {
        val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
        val vm = host.add(ConnectionTestViewModel(g.settingsRepository, g.conditions))
        backgroundScope.launch { vm.state.collect {} }
        runCurrent()
        return Fixture(g, vm)
    }

    private fun Fixture.stream(body: String = passing, status: HttpStatusCode = HttpStatusCode.OK) {
        graph.http = { respond(body, status, headersOf(HttpHeaders.ContentType, "text/event-stream")) }
    }

    @Test
    fun `a saved provider goes from idle to running to its checks, with one request on its saved key`() = runTest {
        val f = fixture()
        f.graph.settingsRepository.saveProvider(azure, "fake-key")
        // The provider answers once the test has looked at the running state.
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        f.graph.http = { answer.await(); respond(passing, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream")) }
        assertEquals(ConnectionTestState.Idle, f.vm.state.value.of(azure.id))

        f.vm.run(azure.id)
        runCurrent()
        assertEquals(ConnectionTestState.Running, f.vm.state.value.of(azure.id))
        // A second tap while it runs sends nothing more.
        f.vm.run(azure.id)
        runCurrent()
        answer.complete(Unit)
        advanceUntilIdle()

        val done = assertIs<ConnectionTestState.Done>(f.vm.state.first { it.of(azure.id) is ConnectionTestState.Done }.of(azure.id))
        assertTrue(done.report.passed, done.report.toString())
        assertEquals(azure, done.config)
        val sent = f.graph.requests.single()
        assertEquals("https://res.openai.azure.com/openai/v1/chat/completions", sent.url.toString())
        assertEquals("fake-key", sent.headers["api-key"])
        assertNull(sent.headers[HttpHeaders.Authorization])
        val body = (sent.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
        assertTrue("\"model\":\"my-deployment\"" in body, body)
    }

    @Test
    fun `a refused key and an unreachable address end in their checks, and Test runs again after a result`() = runTest {
        val f = fixture()
        f.graph.settingsRepository.saveProvider(azure, "fake-key")
        f.stream("""{"error":{"code":"401","message":"Access denied due to invalid subscription key or wrong API endpoint."}}""", HttpStatusCode.Unauthorized)
        f.vm.run(azure.id)
        advanceUntilIdle()
        val refused = assertIs<ConnectionTestState.Done>(f.vm.state.value.of(azure.id))
        assertEquals(ConnectionProblem.WRONG_KEY, refused.report.checks[0].problem)
        assertEquals(listOf(CheckOutcome.FAIL, CheckOutcome.SKIPPED, CheckOutcome.SKIPPED, CheckOutcome.SKIPPED), refused.report.checks.map { it.outcome })

        f.graph.http = { throw java.net.UnknownHostException("res.openai.azure.com") }
        f.vm.run(azure.id)
        advanceUntilIdle()
        val unreachable = assertIs<ConnectionTestState.Done>(f.vm.state.value.of(azure.id))
        assertEquals(ConnectionProblem.UNREACHABLE, unreachable.report.checks[0].problem)
        assertEquals(2, f.graph.requests.size)
    }

    @Test
    fun `a provider without its key isn't asked, and says why`() = runTest {
        val f = fixture()
        f.graph.settingsRepository.saveProvider(azure, null)
        f.stream()
        f.vm.run(azure.id)
        advanceUntilIdle()
        val notRun = assertIs<ConnectionTestState.NotRun>(f.vm.state.value.of(azure.id))
        assertIs<EngineText.Res>(notRun.problem)
        assertTrue(f.graph.requests.isEmpty())
    }

    @Test
    fun `a provider that isn't saved, or runs on the phone, fails without a request`() = runTest {
        val f = fixture()
        f.vm.run("missing")
        advanceUntilIdle()
        assertEquals(ConnectionTestState.Failed(null), f.vm.state.value.of("missing"))

        val phone = ProviderConfig("p", "On this phone", ApiFormat.ON_DEVICE, "", "gemma-4-e2b", requiresKey = false)
        f.graph.settingsRepository.saveProvider(phone, null)
        f.vm.run(phone.id)
        advanceUntilIdle()
        assertEquals(ConnectionTestState.Failed(null), f.vm.state.value.of(phone.id))
        assertTrue(f.graph.requests.isEmpty())
    }

    @Test
    fun `a result is dropped once the provider is saved differently or removed`() = runTest {
        val f = fixture()
        f.graph.settingsRepository.saveProvider(azure, "fake-key")
        f.stream()
        f.vm.run(azure.id)
        advanceUntilIdle()
        assertIs<ConnectionTestState.Done>(f.vm.state.value.of(azure.id))

        // Saved again as it was (a new key, say): the result still describes these settings.
        f.graph.settingsRepository.saveProvider(azure, "fake-key-2")
        advanceUntilIdle()
        assertIs<ConnectionTestState.Done>(f.vm.state.value.of(azure.id))

        f.graph.settingsRepository.saveProvider(azure.copy(model = "other-deployment"), null)
        advanceUntilIdle()
        assertEquals(ConnectionTestState.Idle, f.vm.state.value.of(azure.id))

        f.vm.run(azure.id)
        advanceUntilIdle()
        assertIs<ConnectionTestState.Done>(f.vm.state.value.of(azure.id))
        f.graph.settingsRepository.deleteProvider(azure.id)
        advanceUntilIdle()
        assertEquals(ConnectionTestState.Idle, f.vm.state.value.of(azure.id))
    }

    @Test
    fun `the editor's save clears a result, also when only the key changed, and a missing-key card`() = runTest {
        val f = fixture()
        // No key yet: the card says so, and stays until the editor saves.
        f.graph.settingsRepository.saveProvider(azure, null)
        f.vm.run(azure.id)
        advanceUntilIdle()
        assertIs<ConnectionTestState.NotRun>(f.vm.state.value.of(azure.id))
        f.vm.actions.clear(azure.id)
        f.graph.settingsRepository.saveProvider(azure, "fake-typo")
        advanceUntilIdle()
        assertEquals(ConnectionTestState.Idle, f.vm.state.value.of(azure.id))

        // A refused key, then a new key saved with the same config: the old failure is gone.
        f.stream("""{"error":{"code":"401","message":"Access denied"}}""", HttpStatusCode.Unauthorized)
        f.vm.run(azure.id)
        advanceUntilIdle()
        assertIs<ConnectionTestState.Done>(f.vm.state.value.of(azure.id))
        f.vm.actions.clear(azure.id)
        f.graph.settingsRepository.saveProvider(azure, "fake-fixed")
        advanceUntilIdle()
        assertEquals(ConnectionTestState.Idle, f.vm.state.value.of(azure.id))

        // A test still running when the editor saves ends without a result.
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        f.graph.http = { answer.await(); respond(passing, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream")) }
        f.vm.run(azure.id)
        runCurrent()
        assertEquals(ConnectionTestState.Running, f.vm.state.value.of(azure.id))
        f.vm.actions.clear(azure.id)
        answer.complete(Unit)
        advanceUntilIdle()
        assertEquals(ConnectionTestState.Idle, f.vm.state.value.of(azure.id))
    }

    @Test
    fun `offline follows the phone's network`() = runTest {
        val f = fixture()
        assertEquals(false, f.vm.state.value.offline)
        f.graph.conditions.set(DeviceState(network = NetworkKind.NONE))
        advanceUntilIdle()
        assertEquals(true, f.vm.state.value.offline)
        f.graph.conditions.set(DeviceState(network = NetworkKind.METERED))
        advanceUntilIdle()
        assertEquals(false, f.vm.state.value.offline)
    }

    @Test
    fun `the editor's Test is off for new providers, unsaved changes, missing keys or sign-ins, and offline`() {
        val keyed = azure
        assertEquals(TestBlock.NEW, TestBlock.of(keyed, isNew = true, unsaved = false, hasCredential = true, offline = false))
        assertEquals(TestBlock.UNSAVED, TestBlock.of(keyed, isNew = false, unsaved = true, hasCredential = true, offline = false))
        assertEquals(TestBlock.ADDRESS, TestBlock.of(keyed.copy(addressUnconfirmed = true), isNew = false, unsaved = false, hasCredential = true, offline = false))
        assertEquals(TestBlock.NO_KEY, TestBlock.of(keyed, isNew = false, unsaved = false, hasCredential = false, offline = false))
        val chatGpt = ProviderConfig("c", "ChatGPT (your plan)", ApiFormat.CHATGPT, "https://api.openai.com/v1", "gpt-6", requiresKey = false)
        assertEquals(TestBlock.SIGNED_OUT, TestBlock.of(chatGpt, isNew = false, unsaved = false, hasCredential = false, offline = false))
        assertEquals(TestBlock.OFFLINE, TestBlock.of(keyed, isNew = false, unsaved = false, hasCredential = true, offline = true))
        assertNull(TestBlock.of(keyed, isNew = false, unsaved = false, hasCredential = true, offline = false))
        assertTrue(TestBlock.offered(keyed))
        assertTrue(!TestBlock.offered(ProviderConfig("p", "On this phone", ApiFormat.ON_DEVICE, "", "gemma-4-e2b", requiresKey = false)))
    }
}
