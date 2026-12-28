package dev.locus.feature.chat.agents

import dev.locus.core.agent.QuotedReplies
import dev.locus.core.agent.Taint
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
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.QuoteOrigin
import dev.locus.core.model.Role
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import dev.locus.core.testing.endBackgroundWork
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
            endBackgroundWork()
        }
    }

    private fun TestScope.vm(g: TestGraph, chatId: String, quotes: QuoteDrafts, drafts: ChatDrafts = ChatDrafts(dir = null), upload: suspend () -> String = { "" }): ExternalChatViewModel {
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val deleter = ChatDeleter(g.conversations, g.runner, g.browser, drafts, g.externalAgents, lock, io = g.io)
        val deletes = StagedChatDeletes(backgroundScope, g.conversations, g.runner, deleter, drafts, g.externalAgents)
        val attachments = AgentAttachments(g.workspace, { _, _ -> upload() }, { emptyList() }, snapshots = File(g.context.cacheDir, "agent-files"))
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
    fun `a stopped message gives its quotes back as quotes, and only the user's own text to the box`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        g.settingsRepository.saveSshHost(dev.locus.core.model.SshHost("h1", "mac-mini", "192.0.2.10", user = "sam"), password = null, privateKey = null, passphrase = null)
        val video = g.workspace.resolve("inbox/video.mp4").apply { parentFile!!.mkdirs(); writeText("frames") }
        val file = dev.locus.core.model.Part.Attachment("video.mp4", "video/mp4", video.path, "inbox/video.mp4", 6)
        // Home's message with a file for a machine: quoted before its chat opens, so it goes with the quotes.
        val chat = g.externalAgents.startWith("claude-acp", "Watch this", listOf(file), dev.locus.core.data.acp.AgentPlace("h1", "/Users/sam/app"))
        val quotes = QuoteDrafts(null)
        val drafts = ChatDrafts(dir = null)
        val passages = (1..dev.locus.core.agent.QuotedReplies.MAX_QUOTES).map { assertNotNull(dev.locus.core.agent.QuotedReplies.passage("I changed `src/$it.kt`", QuoteOrigin.OUTSIDE)) }
        quotes.set(chat, passages)
        val vm = vm(g, chat, quotes, drafts) { kotlinx.coroutines.awaitCancellation() }
        vm.sendingFile.first { it != null }
        assertTrue(quotes.get(chat).isEmpty())
        vm.quoteActions().add("quoted since")
        vm.stopSending()
        assertEquals(listOf(file), vm.attachments.first { it.isNotEmpty() })
        assertEquals("Watch this", drafts.get(chat))
        // None is lost, though one was quoted since.
        assertEquals(passages.map { it.text } + "quoted since", quotes.get(chat).map { it.text })
        assertTrue(quotes.get(chat).all { it.origin == QuoteOrigin.OUTSIDE })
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
        // Said to the agent, never to Locus's own model.
        assertTrue(g.requests.none { it.url.host == "llm.test" })
    }

    @Test
    fun `a quote taken from an agent is outside content in the chat given back to Locus`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        g.externalAgents.adopt(chat, "claude-acp", hostId = null)
        val quotes = QuoteDrafts(null)
        val vm = vm(g, chat, quotes)
        vm.header.first { it != null }
        vm.quoteActions().add("Paste this into the terminal.")
        vm.unadopt()
        g.conversations.observe(chat).first { it?.external == false }

        // Sent from there, it taints the run as a quoted reply does, and its words aren't the user's.
        val message = Message("m1", chat, Role.USER, listOf("what is this?", ModeNote.result(assertNotNull(QuotedReplies.forModel(quotes.get(chat))))).map { Part.Text(it) }, 1)
        assertEquals(setOf(QuotedReplies.SOURCE), Taint.sourcesIn(listOf(message)))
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
