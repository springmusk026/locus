package dev.locus.feature.chat

import dev.locus.core.data.agent.RunState
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ProviderConfig
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** #765: while a run is on a backup model, the header's meter (and `/context`) measures against the backup's window. */
class FallbackMeterTest {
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

    private val primary = ScriptedProvider.config.copy(contextWindow = 200_000)

    private fun settings(backup: ProviderConfig) = AppSettings(
        providers = listOf(primary, backup), defaultProviderId = primary.id, fallbackModels = listOf(ModelRef(backup.id, backup.model)),
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    /**
     * A chat whose own model refuses its first request, so the run moves to [backup], whose reply is held open in
     * the returned channel until the test writes and closes it.
     */
    private suspend fun TestScope.onBackup(backup: ProviderConfig): Pair<ChatViewModel, ByteChannel> {
        val g = TestGraph(backgroundScope, settings(backup), dispatcher = StandardTestDispatcher(testScheduler))
        val reply = ByteChannel()
        var calls = 0
        g.http = { request ->
            when {
                request.url.host != "llm.test" -> respond("", HttpStatusCode.NotFound)
                ++calls == 1 -> respond("""{"error":{"message":"bad key"}}""", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.ContentType, "application/json"))
                else -> respond(reply, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        }
        val chat = g.conversations.create(primary.id).id
        val vm = host.add(ChatViewModel(chat, g.conversations, g.settingsRepository, g.directory, g.runner, g.browser, g.workspaceRepository, g.library, g.workspace, g.onDevice, g.sentRequests, g.sideQuestions, g.changes, g.compute, g.receipts))
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        assertEquals(200_000, vm.uiState.first { !it.loading && it.provider != null }.tokens.window, "the chat's own model's window before the run")
        vm.send("hi")
        return vm to reply
    }

    private suspend fun ByteChannel.finish() {
        writeStringUtf8(ScriptedProvider.text("From the backup."))
        flush()
        close()
    }

    @Test
    fun `on a backup the meter measures against its window, and the chat's own again once the run ends`() = runTest {
        val (vm, reply) = onBackup(ScriptedProvider.config.copy(id = "backup", name = "Backup", model = "backup-model", contextWindow = 16_000))
        val serving = vm.uiState.first { it.run.running && it.run.fellBack }
        assertEquals(16_000, serving.tokens.window)

        reply.finish()
        val done = vm.uiState.first { !it.run.running && it.items.isNotEmpty() && !it.run.fellBack }
        assertEquals(200_000, done.tokens.window)
    }

    @Test
    fun `a backup whose window is unknown shows no ring, not the chat model's window`() = runTest {
        val (vm, reply) = onBackup(ScriptedProvider.config.copy(id = "backup", name = "Backup", model = "backup-model", contextWindow = null))
        val serving = vm.uiState.first { it.run.running && it.run.fellBack }
        assertNull(serving.tokens.window)
        reply.finish()
        assertEquals(200_000, vm.uiState.first { !it.run.running && !it.run.fellBack && it.items.isNotEmpty() }.tokens.window)
    }

    @Test
    fun `meterWindow uses the served window only while a run is on a backup`() {
        assertEquals(16_000, meterWindow(RunState(running = true, fellBack = true, servedWindow = 16_000)) { 200_000 })
        assertNull(meterWindow(RunState(running = true, fellBack = true, servedWindow = null)) { 200_000 })
        assertEquals(200_000, meterWindow(RunState(running = true)) { 200_000 })
        // A finished run's backup no longer counts, even if a stale value were left.
        assertEquals(200_000, meterWindow(RunState(running = false, fellBack = true, servedWindow = 16_000)) { 200_000 })
    }
}
