package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AgentAttachments
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.repository.QuoteDrafts
import dev.locus.core.model.AppSettings
import dev.locus.core.model.QuoteOrigin
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import dev.locus.feature.chat.StagedChatDeletes
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A coding agent's chat quotes too (docs/design/quote-reply.md): plain Markdown to the agent, the user's words alone searched for files. */
class ExternalQuotesTest {
    @get:Rule val main = MainDispatcherRule()

    private val host = ViewModelHost()
    private val settings = AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id)

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    private fun TestScope.vm(g: TestGraph, chatId: String, quotes: QuoteDrafts): ExternalChatViewModel {
        val drafts = ChatDrafts(dir = null)
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val deleter = ChatDeleter(g.conversations, g.runner, g.browser, drafts, g.externalAgents, lock, io = g.io)
        val deletes = StagedChatDeletes(backgroundScope, g.conversations, g.runner, deleter, drafts, g.externalAgents)
        val attachments = AgentAttachments(g.workspace, { _, _ -> "" }, { emptyList() }, snapshots = File(g.context.cacheDir, "agent-files"))
        return host.add(
            ExternalChatViewModel(chatId, g.externalAgents, g.changes, g.workspaceRepository, g.conversations, drafts, g.workspace, g.projects, attachments, deletes, quotes),
        )
    }

    @Test
    fun `the message is the quotes as Markdown, then the box, and only the user's words name files to send`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val garden = assertNotNull(g.projects.create("Garden"))
        listOf("a.md", "b.md").forEach { g.workspace.resolve("projects/garden/$it").apply { parentFile!!.mkdirs(); writeText("# $it") } }
        val chat = g.externalAgents.create("claude-acp", garden.id, hostId = null)
        val dir = Files.createTempDirectory("agent-quotes").toFile()
        val quotes = QuoteDrafts(dir)
        val vm = vm(g, chat, quotes)
        vm.state.first { (it.phase as? ExternalPhase.Offline)?.problem is ExternalProblem.LinuxMissing }

        vm.quoteActions().add("Edit `a.md` first.\n\nThen ship.")
        vm.quoteActions().setComment(quotes.get(chat).single().id, "why first?")
        runCurrent()
        // Kept like the box: a fresh store on the same folder has it, as outside content.
        assertEquals(listOf(QuoteOrigin.OUTSIDE), QuoteDrafts(dir).get(chat).map { it.origin })

        assertTrue(vm.send("and look at `b.md`"))
        val unsent = vm.state.first { it.unsent != null }
        val user = unsent.transcript.items.filterIsInstance<ExternalItem.User>().single()
        assertEquals("> Edit `a.md` first.\n>\n> Then ship.\n\nwhy first?\n\nand look at `b.md`", user.text)
        assertEquals(listOf("b.md"), user.attachments.map { it.name })
        assertTrue(quotes.get(chat).isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `spoken in voice mode, a message leaves the quotes waiting`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val chat = g.externalAgents.create("claude-acp", null, hostId = null)
        val quotes = QuoteDrafts(null)
        val vm = vm(g, chat, quotes)
        vm.state.first { (it.phase as? ExternalPhase.Offline)?.problem is ExternalProblem.LinuxMissing }
        vm.quoteActions().add("for the box")
        vm.sendSpoken("run the tests")
        val user = vm.state.first { it.unsent != null }.transcript.items.filterIsInstance<ExternalItem.User>().single()
        assertEquals("run the tests", user.text)
        assertEquals(listOf("for the box"), quotes.get(chat).map { it.text })
    }

    @Test
    fun `switching to another agent takes the quotes to the new chat`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val chat = g.externalAgents.create("claude-acp", null, hostId = null)
        val quotes = QuoteDrafts(null)
        val vm = vm(g, chat, quotes)
        vm.header.first { it != null }
        vm.quoteActions().add("take me along")
        val opened = kotlinx.coroutines.CompletableDeferred<String>()
        vm.switchTo("codex-acp", "") { id, _ -> opened.complete(id) }
        val id = opened.await()
        assertEquals(listOf("take me along"), quotes.get(id).map { it.text })
        assertTrue(quotes.get(chat).isEmpty())
    }
}
