package dev.locus.feature.chat

import dev.locus.core.model.AppSettings
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration

/** A silent on-device reply in the chat that waits for it (docs/design/ondevice-silence.md), over the real runner. */
class ModelSilentTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private class Fixture(val graph: TestGraph, val chat: String, val vm: ChatViewModel)

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    /** A chat whose reply never says anything, and whose engine reports that for [silent] (this chat when null). */
    private suspend fun TestScope.waiting(silent: String? = null): Fixture {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val chat = g.conversations.create(settings.defaultProviderId).id
        val vm = host.add(ChatViewModel(chat, g.conversations, g.settingsRepository, g.directory, g.runner, g.browser, g.workspaceRepository, g.library, g.workspace, g.onDevice, g.sentRequests, g.sideQuestions, g.changes, g.compute, g.receipts))
        backgroundScope.launch { vm.uiState.collect {} }
        backgroundScope.launch { vm.modelSilent.collect {} }
        runCurrent()
        val asked = CompletableDeferred<Unit>()
        g.http = {
            asked.complete(Unit)
            awaitCancellation()
            respond("")
        }
        vm.send("hello")
        asked.await()
        vm.uiState.first { it.run.running }
        g.onDevice.firstToken.started(silent ?: chat, after = Duration.ZERO)
        g.onDevice.firstToken.silentChat.first { it != null }
        return Fixture(g, chat, vm)
    }

    @Test
    fun `the notice shows until the first token, and nothing stops by itself`() = runTest {
        val f = waiting()
        assertTrue(f.vm.modelSilent.first { it })
        assertTrue(f.vm.uiState.value.run.running)
        f.graph.onDevice.firstToken.over()
        assertFalse(f.vm.modelSilent.first { !it })
        assertTrue(f.vm.uiState.value.run.running)
    }

    @Test
    fun `Stop ends the silent run`() = runTest {
        val f = waiting()
        f.vm.stop()
        assertFalse(f.vm.uiState.first { !it.run.running }.run.running)
    }

    @Test
    fun `picking another model stops the silent reply, picking the same one doesn't`() = runTest {
        val f = waiting()
        f.vm.setModel(settings.defaultProviderId.orEmpty(), null).join()
        runCurrent()
        assertTrue(f.vm.uiState.value.run.running, "the same model: it goes on waiting")

        f.vm.setModel(settings.defaultProviderId.orEmpty(), "other-model").join()
        assertFalse(f.vm.uiState.first { !it.run.running }.run.running)
        assertEquals("other-model", f.graph.conversations.get(f.chat)?.modelOverride)
    }

    @Test
    fun `another chat's silent reply isn't this chat's`() = runTest {
        val f = waiting(silent = "another-chat")
        runCurrent()
        assertFalse(f.vm.modelSilent.value)
        f.vm.setModel(settings.defaultProviderId.orEmpty(), "other-model").join()
        runCurrent()
        assertTrue(f.vm.uiState.value.run.running, "a model picked for the next message, as before")
    }
}
