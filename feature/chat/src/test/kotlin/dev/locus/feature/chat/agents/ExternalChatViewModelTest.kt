package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AgentAttachments
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AcpSessionInfo
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.model.AppSettings
import dev.locus.core.model.CustomAgent
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import dev.locus.core.testing.endBackgroundWork
import dev.locus.feature.chat.StagedChatDeletes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An agent chat's model over the test graph, with Locus's Linux not installed: the agent never starts, so what's
 * covered is what the chat does without one (the header, a message that can't go, the box, other agents, a new chat
 * with another agent, earlier sessions, giving the chat back). Turns with a running agent are core:data's tests.
 */
class ExternalChatViewModelTest {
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

    private class Chat(val graph: TestGraph, val drafts: ChatDrafts, val id: String, val vm: ExternalChatViewModel)

    private fun TestScope.graph() = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))

    /** The screen's model for chat [id] (made with [agentId] when null) in [projectId]'s folder. */
    private suspend fun TestScope.chat(g: TestGraph = graph(), id: String? = null, agentId: String = "claude-acp", projectId: String? = null, attachments: AgentAttachments = AgentAttachments(g.workspace, { _, _ -> "" }, { emptyList() }, snapshots = File(g.context.cacheDir, "agent-files")), drafts: ChatDrafts = ChatDrafts(dir = null)): Chat {
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val deleter = ChatDeleter(g.conversations, g.runner, g.browser, drafts, g.externalAgents, lock, io = g.io)
        val deletes = StagedChatDeletes(backgroundScope, g.conversations, g.runner, deleter, drafts, g.externalAgents)
        val chatId = id ?: g.externalAgents.create(agentId, projectId, hostId = null)
        val vm = host.add(ExternalChatViewModel(chatId, g.externalAgents, g.changes, g.workspaceRepository, g.conversations, drafts, g.workspace, g.projects, attachments, deletes))
        return Chat(g, drafts, chatId, vm)
    }

    /** The chat once its agent's start failed for want of Linux. */
    private suspend fun Chat.offline(): ExternalChatState =
        vm.state.first { (it.phase as? ExternalPhase.Offline)?.problem is ExternalProblem.LinuxMissing }

    @Test
    fun `a chat that's gone says so, and Send keeps the text in the box`() = runTest {
        val c = chat(id = "no-such-chat")
        assertEquals(false, c.vm.found.first { it != null })
        assertFalse(c.vm.send("Fix the build"))
        assertNull(c.vm.header.value)
        assertNull(c.vm.resend())
        assertNull(c.vm.answer(1, "allow"))
    }

    @Test
    fun `the header names the chat, its agent and project, and says Linux is missing`() = runTest {
        val g = graph()
        val garden = assertNotNull(g.projects.create("Garden"))
        val c = chat(g, projectId = garden.id)
        assertEquals(true, c.vm.found.first { it != null })
        val header = assertNotNull(c.vm.header.first { it != null })
        assertEquals("Claude", header.title)
        assertEquals("claude-acp", header.spec.id)
        assertEquals(ExternalWhere.Phone("projects/garden"), header.where)
        assertEquals(garden.id, header.projectId)
        assertEquals("Garden", header.projectName)
        assertFalse(header.adopted)
        assertEquals("Claude", c.vm.title.first { it.isNotEmpty() })
        c.offline()
    }

    @Test
    fun `what the agent is told follows the switch for this project and agent`() = runTest {
        val g = graph()
        val garden = assertNotNull(g.projects.create("Garden"))
        g.projects.setInstructions(garden.id, "Water the plants.")
        val c = chat(g, projectId = garden.id)
        c.vm.header.first { it != null }
        c.vm.brief.actions.onShow()
        val off = assertNotNull(c.vm.brief.state.first { it != null })
        assertEquals(dev.locus.core.data.acp.AgentBrief.Instructions.OFF, off.instructions)
        assertFalse("Water the plants." in off.text)
        c.vm.brief.actions.onInstructions(true)
        val on = assertNotNull(c.vm.brief.state.first { it?.instructions == dev.locus.core.data.acp.AgentBrief.Instructions.SENT })
        assertTrue(on.text.endsWith("Water the plants."))
        assertEquals(mapOf(garden.id to setOf("claude-acp")), g.settingsRepository.current().agentInstructions)
    }

    @Test
    fun `a message that can't reach the agent shows, stays unsent and can be taken back for the box`() = runTest {
        val c = chat()
        c.offline()
        c.vm.setDraft("Fix the build")
        assertTrue(c.vm.send("Fix the build"))
        val unsent = c.vm.state.first { it.unsent != null }
        assertEquals("Fix the build", unsent.unsent?.text)
        assertEquals(listOf("Fix the build"), unsent.transcript.items.filterIsInstance<ExternalItem.User>().map { it.text })
        assertNull(c.drafts.get(c.id), "the box is cleared once it's sent")
        // A permission card that no longer waits isn't answered.
        assertEquals(false, c.vm.answer(1, "allow"))
        assertEquals("Fix the build", c.vm.discardUnsent())
        val after = c.vm.state.value
        assertNull(after.unsent)
        assertTrue(after.transcript.items.none { it is ExternalItem.User })
        assertNull(c.vm.discardUnsent())
    }

    private val mac = dev.locus.core.model.SshHost("h1", "mac-mini", "192.0.2.10", user = "sam")

    @Test
    fun `home's message with files for a machine is sent once by its chat, which names a file that couldn't go`() = runTest {
        val g = graph()
        g.settingsRepository.saveSshHost(mac, password = null, privateKey = null, passphrase = null)
        val gone = dev.locus.core.model.Part.Attachment("notes.txt", "text/plain", "/no/such/notes.txt", "inbox/notes.txt", 3)
        val id = g.externalAgents.startWith("claude-acp", "Read this", listOf(gone), dev.locus.core.data.acp.AgentPlace("h1", "/Users/sam/app"))
        val c = chat(g, id = id)
        assertEquals(listOf("notes.txt"), assertNotNull(c.vm.attachNotice.first { it != null }).files.map { it.first })
        assertEquals("Read this", c.vm.state.first { it.unsent != null }.unsent?.text)
        assertTrue(c.vm.attachments.value.isEmpty())
        assertNull(g.externalAgents.takeFirst(id))
    }

    @Test
    fun `on a machine the header says where, whether commands may run there, and when the machine is gone`() = runTest {
        val g = graph()
        g.settingsRepository.saveSshHost(mac, password = null, privateKey = null, passphrase = null)
        val garden = assertNotNull(g.projects.create("Garden"))
        g.settingsRepository.setProjectRemote(garden.id, dev.locus.core.model.ProjectRemote("h1", "/Users/sam/garden"))
        val linked = chat(g, id = g.externalAgents.create("claude-acp", garden.id, "h1"))
        val header = assertNotNull(linked.vm.header.first { it != null })
        assertEquals("mac-mini", header.machine)
        assertFalse(header.awayFromLink)
        assertTrue(header.machineCommands)
        g.settingsRepository.setToolPolicy("ssh_exec", dev.locus.core.model.ToolPolicy.DENY)
        linked.vm.header.first { it?.machineCommands == false }

        val elsewhere = chat(g, id = g.externalAgents.create("claude-acp", garden.id, "h1", folder = "/Users/sam/app"))
        assertTrue(assertNotNull(elsewhere.vm.header.first { it != null }).awayFromLink)

        val old = g.externalAgents.create("claude-acp", null, "h1", folder = "/Users/sam/old")
        g.settingsRepository.deleteSshHost("h1")
        assertTrue(assertNotNull(chat(g, id = old).vm.header.first { it != null }).machineGone)
    }

    @Test
    fun `Switch to on a machine opens the other agent in the same folder there`() = runTest {
        val g = graph()
        g.settingsRepository.saveSshHost(mac, password = null, privateKey = null, passphrase = null)
        val c = chat(g, id = g.externalAgents.create("claude-acp", null, "h1", folder = "/Users/sam/app"))
        c.vm.header.first { it != null }
        val opened = CompletableDeferred<String>()
        c.vm.switchTo("codex-acp", "") { id, _ -> opened.complete(id) }
        val id = opened.await()
        assertEquals("h1" to "/Users/sam/app", g.externalAgents.chats.first().first { it.id == id }.let { it.hostId to it.cwd })
    }

    @Test
    fun `a blank message with nothing attached sends nothing`() = runTest {
        val c = chat()
        c.offline()
        assertTrue(c.vm.send("   "))
        advanceUntilIdle()
        assertTrue(c.vm.state.value.transcript.items.none { it is ExternalItem.User })
        assertNull(c.vm.state.value.unsent)
    }

    @Test
    fun `workspace paths the agent names open in Locus's viewer, and nothing outside it`() = runTest {
        val c = chat()
        c.vm.header.first { it != null }
        assertEquals("projects/garden/build.gradle", c.vm.workspacePathOf("/workspace/projects/garden/build.gradle"))
        assertNull(c.vm.workspacePathOf("/workspace/../etc/passwd"))
        assertNull(c.vm.workspacePathOf("/workspace/a//b"))
        assertNull(c.vm.workspacePathOf("/etc/hosts"))
        assertNull(c.vm.workspacePathOf("/workspaces/x"))
    }

    @Test
    fun `the other agents leave this chat's out, and Switch to opens a new chat in the same project with the box's text`() = runTest {
        val g = graph()
        val garden = assertNotNull(g.projects.create("Garden"))
        val c = chat(g, projectId = garden.id)
        c.vm.header.first { it != null }
        val others = c.vm.others.first { it.isNotEmpty() }
        assertTrue(others.none { it.spec.id == "claude-acp" })
        assertEquals(AgentPhoneStatus.LINUX_MISSING, others.first { it.spec.id == "codex-acp" }.status)

        c.drafts.set(c.id, "Now the tests")
        val opened = CompletableDeferred<Pair<String, String?>>()
        c.vm.switchTo("codex-acp", "Now the tests") { id, draft -> opened.complete(id to draft) }
        val (id, draft) = opened.await()
        assertEquals("Now the tests", draft)
        assertEquals(garden.id, g.conversations.get(id)?.projectId)
        assertEquals("codex-acp", g.externalAgents.chats.first().first { it.id == id }.agentId)
        assertNull(c.drafts.get(c.id), "the text moved to the new chat")
        val blank = CompletableDeferred<String?>()
        c.vm.switchTo("codex-acp", "  ") { _, d -> blank.complete(d) }
        assertNull(blank.await())
        // An agent that isn't there opens nothing, and says so.
        assertFalse(c.vm.refused.value)
        var unknown = false
        c.vm.switchTo("custom-gone", "x") { _, _ -> unknown = true }
        advanceUntilIdle()
        assertFalse(unknown)
        assertTrue(c.vm.refused.value)
        // So does one whose chat couldn't be made; the text stays in the box.
        g.database.failChatUpsert = java.io.IOException("disk full")
        c.vm.setDraft("Now the docs")
        c.vm.switchTo("codex-acp", "Now the docs") { _, _ -> unknown = true }
        c.vm.switchFailed.first()
        assertFalse(unknown)
        advanceUntilIdle()
        assertEquals("Now the docs", c.drafts.get(c.id))
    }

    @Test
    fun `earlier sessions say why the agent can't list them, and picking one opens one chat for it`() = runTest {
        val c = chat()
        c.offline()
        c.vm.showSessions()
        assertIs<SessionsUi.Failed>(c.vm.sessions.first { it is SessionsUi.Failed })
        // Nothing loaded: no next page, nothing to delete.
        c.vm.moreSessions()
        c.vm.deleteSession(AcpSessionInfo("session-1", "/workspace", null, null))
        assertIs<SessionsUi.Failed>(c.vm.sessions.value)
        c.vm.hideSessions()
        assertNull(c.vm.sessions.value)

        val info = AcpSessionInfo("session-1", "/workspace", "Fix the build", null)
        val first = CompletableDeferred<String>()
        c.vm.openSession(info) { first.complete(it) }
        val id = first.await()
        assertTrue(id != c.id)
        assertEquals("Fix the build", c.graph.conversations.get(id)?.title)
        val again = CompletableDeferred<String>()
        c.vm.openSession(info) { again.complete(it) }
        assertEquals(id, again.await())
        assertFalse(c.vm.refused.value, "an open that works says nothing")
    }

    @Test
    fun `an earlier session of a custom agent removed meanwhile opens nothing and says so once`() = runTest {
        val g = graph()
        val custom = CustomAgent("custom-12345678", "Mine", "my-acp")
        g.settingsRepository.putCustomAgent(custom)
        val c = chat(g, agentId = custom.id)
        c.vm.header.first { it != null }
        val said = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { c.vm.refused.collect { said += it } }
        g.settingsRepository.putCustomAgent(custom, remove = true)
        c.vm.showSessions()
        c.vm.sessions.first { it is SessionsUi.Failed }
        var opened = false
        c.vm.openSession(AcpSessionInfo("session-1", "/workspace", null, null)) { opened = true }
        advanceUntilIdle()
        assertFalse(opened)
        assertNull(c.vm.sessions.value, "the sheet closes: it would cover the message")
        assertEquals(listOf(c.id), g.externalAgents.chats.first().map { it.id })
        assertTrue(c.vm.refused.value)
        // The screen showed the message.
        c.vm.refusedShown()
        advanceUntilIdle()
        assertEquals(listOf(false, true, false), said)
    }

    @Test
    fun `a Locus chat turned into the agent's goes back with the box's text while nothing was sent`() = runTest {
        val g = graph()
        val locus = g.conversations.create(ScriptedProvider.config.id)
        assertEquals(dev.locus.core.data.repository.ConversationRepository.Adoption.ADOPTED, g.externalAgents.adopt(locus.id, "claude-acp", hostId = null))
        val c = chat(g, id = locus.id)
        assertTrue(assertNotNull(c.vm.header.first { it?.adopted == true }).adopted)
        c.vm.setDraft("Plan the garden")
        c.vm.unadopt()
        advanceUntilIdle()
        assertNull(g.conversations.get(locus.id)?.agentType)
        assertEquals("Plan the garden", c.drafts.get(locus.id))
    }

    @Test
    fun `a message whose files are still uploading is sent though the chat was left, and names what couldn't go when it's back`() = runTest {
        val g = graph()
        g.settingsRepository.saveSshHost(mac, password = null, privateKey = null, passphrase = null)
        val uploading = CompletableDeferred<Unit>()
        val uploads = AgentAttachments(g.workspace, { _, _ -> uploading.await(); error("the connection dropped") }, { emptyList() }, snapshots = File(g.context.cacheDir, "agent-files"))
        val notes = dev.locus.core.model.Part.Attachment("notes.pdf", "application/pdf", g.workspace.resolve("inbox/notes.pdf").apply { parentFile!!.mkdirs(); writeText("notes") }.path, "inbox/notes.pdf", 5)
        val id = g.externalAgents.startWith("claude-acp", "Read this", listOf(notes), dev.locus.core.data.acp.AgentPlace("h1", "/Users/sam/app"))
        val c = chat(g, id = id, attachments = uploads)
        val session = g.externalAgents.open(id)!!
        while (!session.sends.busy) kotlinx.coroutines.delay(10)
        host.clear()
        uploading.complete(Unit)
        assertEquals("Read this", session.state.first { it.unsent != null }.unsent?.text)
        // The chat opened again says which file stayed behind, once.
        val back = chat(g, id = c.id, attachments = uploads)
        assertEquals(listOf("notes.pdf"), assertNotNull(back.vm.attachNotice.first { it != null }).files.map { it.first })
        session.sends.leftOut.first { it.isEmpty() }
    }

    @Test
    fun `a file on its way is named after a moment, and Stop gives the message and its files back to the box`() = runTest {
        val g = graph()
        g.settingsRepository.saveSshHost(mac, password = null, privateKey = null, passphrase = null)
        val uploads = AgentAttachments(g.workspace, { _, _ -> kotlinx.coroutines.awaitCancellation() }, { emptyList() }, snapshots = File(g.context.cacheDir, "agent-files"))
        val video = dev.locus.core.model.Part.Attachment("video.mp4", "video/mp4", g.workspace.resolve("inbox/video.mp4").apply { parentFile!!.mkdirs(); writeText("frames") }.path, "inbox/video.mp4", 6)
        val id = g.externalAgents.startWith("claude-acp", "Watch this", listOf(video), dev.locus.core.data.acp.AgentPlace("h1", "/Users/sam/app"))
        // The screen that sent it is closed; the one opened after it can stop the upload too.
        val drafts = ChatDrafts(dir = null)
        chat(g, id = id, attachments = uploads, drafts = drafts)
        val session = g.externalAgents.open(id)!!
        session.sends.file.first { it != null }
        host.clear()
        val c = chat(g, id = id, attachments = uploads, drafts = drafts)
        assertEquals("video.mp4", c.vm.sendingFile.first { it != null })
        c.vm.setDraft("Also this")
        c.vm.stopSending()
        c.vm.sendingFile.first { it == null }
        assertEquals(listOf(video), c.vm.attachments.first { it.isNotEmpty() })
        session.sends.idle()
        assertTrue(File(video.path).exists())
        assertTrue(session.state.value.transcript.items.none { it is ExternalItem.User } && session.state.value.unsent == null, "nothing was sent")
        assertNull(c.vm.attachNotice.value, "a stopped file isn't one that couldn't go")
        assertEquals("Watch this", c.vm.returned.first { it != null })
        assertEquals("Also this\n\nWatch this", drafts.get(id))
        // Nothing left to stop: the message isn't given back twice.
        c.vm.stopSending()
        assertEquals(1, c.vm.attachments.value.size)
    }

    @Test
    fun `an undo is told to the agent and to the user after the chat was left and opened again`() = runTest {
        val g = graph()
        val left = chat(g)
        left.offline()
        val owner = dev.locus.core.agent.tools.ChangeOwner(left.id, "t1")
        for (path in listOf("a.md", "b.md")) {
            g.workspace.resolve(path).writeText("new")
            g.changes.record(dev.locus.core.agent.tools.FileChange(owner, "call", "write_file", path, existedBefore = false, beforeTrashId = null))
        }
        // b.md is a link now, so it stays.
        val link = g.workspace.resolve("b.md").toPath()
        java.nio.file.Files.delete(link)
        java.nio.file.Files.createSymbolicLink(link, java.nio.file.Path.of("nowhere"))
        left.vm.changeActions.undoTurn("t1")
        g.changes.observe(left.id).first { list -> list.any { it.undone } }
        advanceUntilIdle()
        host.clear()

        val back = chat(g, id = left.id)
        back.offline()
        assertEquals(dev.locus.core.data.repository.UndoOutcome(restored = listOf("a.md"), failed = listOf("b.md")), back.vm.undoProblems.first())
        assertTrue(back.vm.send("Go on"))
        back.vm.state.first { it.unsent != null }
        // It never reached the agent, so the note waits for the message that does (ExternalUnsentTest).
        assertEquals(listOf("a.md"), g.changes.undoNotes.take(left.id)?.undone)
    }

    @Test
    fun `words given back while the chat is open go to its box once, and what was typed is kept`() = runTest {
        val c = chat()
        c.offline()
        c.vm.setDraft("Half a thought")
        c.drafts.add(c.id, "Ship it")
        c.drafts.add(c.id, "And tag it")
        advanceUntilIdle()
        assertEquals("Ship it\n\nAnd tag it", c.vm.returned.value)
        assertEquals("Half a thought\n\nShip it\n\nAnd tag it", c.drafts.get(c.id))
        c.vm.returnedDone("Ship it\n\nAnd tag it")
        assertNull(c.vm.returned.value)
        assertNull(c.drafts.take(c.id))
    }
}
