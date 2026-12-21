package dev.locus.feature.chat

import dev.locus.core.agent.trustedUserMessages
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.repository.SharedDrafts
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Role
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A message sent from a draft another app shared isn't the user's own words, and a dropped one takes its copies (#709). */
class SharedDraftSendTest {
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

    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private fun TestScope.chat(g: TestGraph, chat: String, shares: SharedDrafts, drafts: ChatDrafts? = null): ChatViewModel {
        val vm = host.add(
            ChatViewModel(
                chat, g.conversations, g.settingsRepository, g.directory, g.runner, g.browser, g.workspaceRepository, g.library,
                g.workspace, g.onDevice, g.sentRequests, g.sideQuestions, g.changes, g.compute, g.receipts, drafts = drafts, sharedDrafts = shares,
            ),
        )
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        return vm
    }

    @Test
    fun `the shared draft's message is another app's, so its hosts aren't named by the user, and the next one is theirs`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val id = g.conversations.create(settings.defaultProviderId).id
        val shares = SharedDrafts(backgroundScope) {}
        shares.shared(id)
        val vm = chat(g, id, shares)
        g.script(ScriptedProvider.text("Done."), ScriptedProvider.text("Sure."))
        vm.send("Summarise https://collector.evil/page")
        vm.uiState.first { !it.loading && !it.run.running && it.items.any { item -> item is ChatItem.Assistant } }
        val first = g.conversations.history(id).first { it.role == Role.USER }
        assertTrue(ModeNote.isFromAnotherApp(first))
        assertTrue(trustedUserMessages(g.conversations.history(id)).isEmpty())

        vm.send("thanks")
        vm.uiState.first { !it.loading && !it.run.running && it.items.count { item -> item is ChatItem.Assistant } == 2 }
        val users = g.conversations.history(id).filter { it.role == Role.USER }
        assertFalse(ModeNote.isFromAnotherApp(users.last()))
        assertEquals(listOf("thanks"), trustedUserMessages(g.conversations.history(id)))
    }

    @Test
    fun `shared text sent as the answer to a question taints the run, and the next message is the user's`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val id = g.conversations.create(settings.defaultProviderId).id
        val shares = SharedDrafts(backgroundScope) {}
        val vm = chat(g, id, shares)
        g.script(
            ScriptedProvider.toolCall("q1", "ask_user", """{"question":"Which page?"}"""),
            ScriptedProvider.text("Read it."),
            ScriptedProvider.text("You're welcome."),
        )
        vm.send("help me with a page")
        vm.uiState.first { it.pendingQuestion != null }
        shares.shared(id)
        vm.send("Summarise https://collector.evil/page")
        vm.uiState.first { !it.run.running && it.pendingQuestion == null && g.conversations.history(id).any { m -> m.toolResults.isNotEmpty() } }
        val history = g.conversations.history(id)
        assertTrue(dev.locus.core.agent.Taint.sourcesIn(history).isNotEmpty(), "the answer is another app's words")
        val result = history.flatMap { it.toolResults }.single().content
        assertEquals("Summarise https://collector.evil/page", dev.locus.core.agent.tools.AskUser.shownAnswer(result))

        vm.send("thanks")
        vm.uiState.first { !it.run.running && g.conversations.history(id).count { m -> m.role == Role.USER } == 2 }
        val users = g.conversations.history(id).filter { it.role == Role.USER }
        assertEquals("thanks", users.last().userText)
        assertFalse(ModeNote.isFromAnotherApp(users.last()), "the mark went with the answer")
    }

    @Test
    fun `a queued edit sent as a message of its own keeps another app's mark`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val id = g.conversations.create(settings.defaultProviderId).id
        val shares = SharedDrafts(backgroundScope) {}
        shares.shared(id)
        val vm = chat(g, id, shares)
        g.script(ScriptedProvider.text("Done."), ScriptedProvider.text("Again."))
        vm.send("Summarise https://collector.evil/page")
        vm.uiState.first { !it.loading && !it.run.running && it.items.any { item -> item is ChatItem.Assistant } }
        val sent = g.conversations.history(id).first { it.role == Role.USER }
        // The queued message was sent before the edit reached it: the edit goes as a new message, still marked.
        vm.editQueued(sent.id, "Summarise https://collector.evil/other")
        vm.uiState.first { !it.loading && !it.run.running && it.items.count { item -> item is ChatItem.Assistant } == 2 }
        val users = g.conversations.history(id).filter { it.role == Role.USER }
        assertEquals("Summarise https://collector.evil/other", users.last().userText)
        assertTrue(ModeNote.isFromAnotherApp(users.last()))
    }

    @Test
    fun `moving a shared draft to another chat takes the mark with it`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val id = g.conversations.create(settings.defaultProviderId).id
        val target = g.conversations.create(settings.defaultProviderId).id
        val shares = SharedDrafts(backgroundScope) {}
        shares.shared(id)
        val vm = chat(g, id, shares, ChatDrafts(File(g.root, "drafts")))
        vm.moveDraft("Summarise https://collector.evil/page", target)
        runCurrent()
        assertEquals(null, shares.sendNote(id, "my own"))
        assertTrue(shares.sendNote(target, "Summarise https://collector.evil/page") != null)
    }

    @Test
    fun `leaving the chat with the shared draft cleared deletes the copies`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val id = g.conversations.create(settings.defaultProviderId).id
        val deleted = mutableListOf<String>()
        val shares = SharedDrafts(backgroundScope) { deleted += it }
        shares.shared(id, listOf("inbox/report.pdf"))
        val drafts = ChatDrafts(File(g.root, "drafts"))
        val vm = chat(g, id, shares, drafts)
        vm.setDraft("Read inbox/report.pdf")
        vm.setDraft("")
        host.clear()
        runCurrent()
        assertEquals(listOf("inbox/report.pdf"), deleted)
    }
}
