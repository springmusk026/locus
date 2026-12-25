package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpSessionInfo
import dev.locus.core.data.acp.AcpSessionPage
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.export.ShareCopies
import dev.locus.core.data.lock.AppLock
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProjectRemote
import dev.locus.core.model.SshHost
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import dev.locus.feature.chat.StagedChatDeletes
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The Agents screen's model over the test graph, with Locus's Linux not installed (so no agent ever starts): how the
 * agents, chats, projects and machines are shown, and what each action does.
 */
class AgentsViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @get:Rule val temp = TemporaryFolder()

    private val host = ViewModelHost()

    private val mac = SshHost(id = "h1", alias = "mac-mini", host = "192.0.2.10", user = "sam")

    private val settings = AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id, sshHosts = listOf(mac))

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    private class Screen(val graph: TestGraph, val copies: ShareCopies, val lock: AppLock, val vm: AgentsViewModel)

    private fun TestScope.screen(): Screen {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val copies = ShareCopies.withoutVault(temp.newFolder())
        val deletes = StagedChatDeletes(backgroundScope, g.conversations, g.runner, g.chatDeleter(shareCopies = copies, external = g.externalAgents))
        val lock = AppLock.forTest(g.settingsRepository, { true }, backgroundScope)
        return Screen(g, copies, lock, host.add(AgentsViewModel(g.externalAgents, g.projects, g.settingsRepository, deletes, lock)))
    }

    /** Waits for the screen's state to say [ok], however many emissions that takes. */
    private suspend fun Screen.until(ok: (AgentsUiState) -> Boolean): AgentsUiState = vm.state.first { it.loaded && ok(it) }

    /** Every value [this] takes from now on, as the screen would see it. */
    private fun TestScope.recorded(flow: kotlinx.coroutines.flow.StateFlow<Boolean>): List<Boolean> {
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { flow.collect { seen += it } }
        return seen
    }

    /** Waits in real time: deletes and share copies run on the real IO dispatcher. */
    private suspend fun eventually(check: suspend () -> Boolean) = withContext(Dispatchers.Default) { withTimeout(WAIT_MS) { while (!check()) delay(POLL_MS) } }

    @Test
    fun `every agent is listed with its state on a phone without Linux, and none counts as signed in`() = runTest {
        val s = screen()
        val state = s.until { true }
        assertEquals(AgentCatalog.builtIn.map { it.id }, state.agents.map { it.spec.id })
        state.agents.forEach { row ->
            // Without Linux, one that can't be installed there (a withdrawn one too) is for a desktop.
            val expected = if (row.spec.phoneInstall != null) AgentPhoneStatus.LINUX_MISSING else AgentPhoneStatus.DESKTOP_ONLY
            assertEquals(expected, row.status, row.spec.id)
            assertFalse(row.signedIn, row.spec.id)
        }
        assertFalse(state.explained)
        s.vm.explained()
        assertTrue(s.until { it.explained }.explained)
        assertTrue(s.graph.settingsRepository.current().externalAgentsExplained)
    }

    @Test
    fun `chats show their agent, project and machine, and a linked project its machine`() = runTest {
        val s = screen()
        val garden = assertNotNull(s.graph.projects.create("Garden"))
        val notes = assertNotNull(s.graph.projects.create("Notes"))
        s.graph.settingsRepository.setProjectRemote(garden.id, ProjectRemote("h1", "/Users/sam/garden"))
        // A machine since removed from Settings: the project's link to it isn't shown.
        s.graph.settingsRepository.setProjectRemote(notes.id, ProjectRemote("gone", "/home/sam/notes"))
        val onPhone = s.graph.externalAgents.create("claude-acp", garden.id, hostId = null)
        val onMac = s.graph.externalAgents.create("codex-acp", garden.id, hostId = "h1")
        // An agent no longer listed keeps its name in its chats.
        val legacy = s.graph.externalAgents.create("gemini", projectId = null, hostId = null)

        val state = s.until { it.chats.size == 3 && it.machines.isNotEmpty() }
        val chats = state.chats.associateBy { it.id }
        assertEquals(AgentChatRow(onPhone, "Claude", "claude-acp", "Claude", null, "Garden", chats.getValue(onPhone).updatedAt), chats[onPhone])
        assertEquals("mac-mini", chats.getValue(onMac).machine)
        assertEquals("Garden", chats.getValue(onMac).projectName)
        assertEquals("Gemini CLI", chats.getValue(legacy).agentName)
        assertNull(chats.getValue(legacy).projectName)
        assertEquals(mapOf(garden.id to AgentMachine("h1", "mac-mini", "/Users/sam/garden")), state.machines)
        assertEquals("/Users/sam/garden", state.whereIn(garden.id).linked?.folder)
        assertNull(state.whereIn(null).linked)
        assertEquals(setOf("Garden", "Notes"), state.projects.map { it.name }.toSet())

        // The machine goes from Settings: its chats say it was removed (no name is left), and its folder isn't offered.
        s.graph.settingsRepository.deleteSshHost("h1")
        val after = s.until { it.machines.isEmpty() }
        assertEquals("", after.chats.first { it.id == onMac }.machine)
        assertTrue(after.whereIn(garden.id).machines.isEmpty())
    }

    @Test
    fun `an agent starts in a folder on a machine without a project, and that's its place next time`() = runTest {
        val s = screen()
        val opened = CompletableDeferred<String>()
        s.vm.start("claude-acp", PlaceChoice("h1", null, "/Users/sam/app")) { opened.complete(it) }
        val id = opened.await()
        val state = s.until { it.chats.isNotEmpty() }
        assertEquals("mac-mini", state.chats.single { it.id == id }.machine)
        assertEquals(dev.locus.core.data.acp.AgentPlace("h1", "/Users/sam/app"), state.whereIn(null).placeOf("claude-acp"))
        assertEquals(listOf("/Users/sam/app"), state.whereIn(null).recents["h1"])
    }

    @Test
    fun `where commands on machines are denied, the screen knows it for each project`() = runTest {
        val s = screen()
        val garden = assertNotNull(s.graph.projects.create("Garden"))
        assertEquals(emptySet(), s.until { it.projects.isNotEmpty() }.deniedIn)
        s.graph.settingsRepository.setToolPolicy("ssh_exec", dev.locus.core.model.ToolPolicy.DENY)
        assertEquals(setOf(null, garden.id), s.until { it.deniedIn.isNotEmpty() }.deniedIn)
    }

    @Test
    fun `Start makes one chat and opens it, however often it's pressed`() = runTest {
        val s = screen()
        val opened = CompletableDeferred<String>()
        var opens = 0
        var startingWhileOpening = false
        s.vm.start("claude-acp", PlaceChoice(null, null, null)) { id ->
            opens++
            // Pressed again while the first press is still under way: ignored.
            startingWhileOpening = s.vm.starting.value
            s.vm.start("claude-acp", PlaceChoice(null, null, null)) { opens++ }
            opened.complete(id)
        }
        val id = opened.await()
        assertTrue(startingWhileOpening)
        assertFalse(s.vm.refused.value)
        s.vm.starting.first { !it }
        assertEquals(1, opens)
        assertEquals(listOf(id), s.until { it.chats.isNotEmpty() }.chats.map { it.id })
    }

    @Test
    fun `Start for a machine the project is no longer linked to, or an agent that's gone, says so once and can be pressed again`() = runTest {
        val s = screen()
        val said = recorded(s.vm.refused)
        val garden = assertNotNull(s.graph.projects.create("Garden"))
        var opened = 0
        s.vm.start("claude-acp", PlaceChoice("h1", garden.id, null)) { opened++ }
        s.vm.starting.first { !it }
        assertTrue(s.vm.refused.value)
        // The screen showed the message.
        s.vm.refusedShown()
        s.vm.start("custom-removed", PlaceChoice(null, null, null)) { opened++ }
        s.vm.starting.first { !it }
        s.vm.refusedShown()
        assertEquals(0, opened)
        assertEquals(emptyList(), s.graph.externalAgents.chats.first())
        // Start still works afterwards, and says nothing.
        val next = CompletableDeferred<String>()
        s.vm.start("claude-acp", PlaceChoice(null, null, null)) { next.complete(it) }
        assertEquals(listOf(next.await()), s.graph.externalAgents.chats.first().map { it.id })
        assertEquals(listOf(false, true, false, true, false), said)
    }

    @Test
    fun `a custom agent is saved cleaned, changed in place and removed, and a blank one is refused`() = runTest {
        val s = screen()
        s.vm.saveCustom("  My agent ", " my-acp --stdio ")
        val added = s.until { it.agents.size == AgentCatalog.builtIn.size + 1 }.agents.last().spec
        assertEquals("My agent", added.name)
        assertEquals("my-acp --stdio", added.command)
        s.vm.saveCustom("Renamed", "my-acp", id = added.id)
        assertEquals("Renamed", s.until { it.agents.last().spec.name == "Renamed" }.agents.last().spec.name)
        s.vm.saveCustom(" ", "my-acp")
        s.vm.saveCustom("Other", "\n")
        assertEquals(1, s.graph.settingsRepository.current().customAgents.size)
        s.vm.removeCustom(added.id)
        assertEquals(AgentCatalog.builtIn.map { it.id }, s.until { it.agents.size == AgentCatalog.builtIn.size }.agents.map { it.spec.id })
    }

    @Test
    fun `sign-out names the agent it was for, and an unknown agent by its id, as not signed out`() = runTest {
        val s = screen()
        s.until { true }
        s.vm.signOut("custom-gone")
        assertEquals("custom-gone" to false, s.vm.signedOut.first { it != null })
        s.vm.signedOutShown()
        assertNull(s.vm.signedOut.value)
        s.vm.signOut("claude-acp")
        assertEquals("Claude", s.vm.signedOut.first { it != null }?.first)
    }

    @Test
    fun `delete removes the chat and its share copies`() = runTest {
        val s = screen()
        val id = s.graph.externalAgents.create("claude-acp", projectId = null, hostId = null)
        val copy = File(s.copies.dir(id), "transcript.md").apply {
            writeText("fake export")
            setLastModified(System.currentTimeMillis() - 2 * ShareCopies.READ_GRACE_MS)
        }
        s.until { it.chats.size == 1 }
        s.vm.delete(id)
        eventually { s.graph.conversations.get(id) == null && !copy.exists() }
        assertEquals(emptyList(), s.until { it.chats.isEmpty() }.chats)
    }

    @Test
    fun `a delete that fails keeps the chat and says so, and one that works says nothing`() = runTest {
        val s = screen()
        val id = s.graph.externalAgents.create("claude-acp", projectId = null, hostId = null)
        s.until { it.chats.size == 1 }
        var said = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { s.vm.deleteFailed.collect { said++ } }
        s.graph.database.failChatDelete = IllegalStateException("database is locked")
        s.vm.delete(id)
        eventually { said == 1 }
        assertNotNull(s.graph.conversations.get(id), "the chat is still there")

        s.graph.database.failChatDelete = null
        s.vm.delete(id)
        eventually { s.graph.conversations.get(id) == null }
        advanceUntilIdle()
        assertEquals(1, said)
    }

    @Test
    fun `delete drops the chat's backup choice and leaves the others`() = runTest {
        val s = screen()
        val id = s.graph.externalAgents.create("claude-acp", projectId = null, hostId = null)
        s.graph.settingsRepository.setChatBackupUse(id, dev.locus.core.model.BackupUse.NONE)
        s.graph.settingsRepository.setChatBackupUse("another-chat", dev.locus.core.model.BackupUse.SAME_PROVIDER)
        s.until { it.chats.size == 1 }
        s.vm.delete(id)
        eventually { s.graph.conversations.get(id) == null && id !in s.graph.settingsRepository.current().chatBackupUse }
        assertEquals(mapOf("another-chat" to dev.locus.core.model.BackupUse.SAME_PROVIDER), s.graph.settingsRepository.current().chatBackupUse)
    }

    @Test
    fun `a locked chat is listed without its title until the session is unlocked`() = runTest {
        val s = screen()
        val locked = s.graph.externalAgents.create("claude-acp", projectId = null, hostId = null, sessionId = "s1", title = "Private plans")
        val open = s.graph.externalAgents.create("claude-acp", projectId = null, hostId = null, sessionId = "s2", title = "Garden")
        s.lock.setChatLocked(locked, true)
        val rows = s.until { st -> st.chats.any { it.redacted } && st.chats.any { !it.redacted } }.chats.associateBy { it.id }
        assertEquals("" to true, rows.getValue(locked).let { it.title to it.redacted })
        assertEquals("Garden" to false, rows.getValue(open).let { it.title to it.redacted })
        // The agent's own list of sessions names it no more than the chat list does.
        val page = AcpSessionPage(listOf(AcpSessionInfo("s1", "/workspace", "Private plans", null), AcpSessionInfo("s2", "/workspace", "Garden", null)), null)
        assertEquals(listOf(null, "Garden"), s.graph.externalAgents.withoutLockedTitles(page, "claude-acp", null, s.lock).sessions.map { it.title })

        s.lock.unlocked()
        assertEquals("Private plans", s.until { st -> st.chats.none { it.redacted } }.chats.first { it.id == locked }.title)
        assertEquals(page, s.graph.externalAgents.withoutLockedTitles(page, "claude-acp", null, s.lock))
    }

    @Test
    fun `earlier sessions say why when the agent can't start, and picking one opens one chat for it`() = runTest {
        val s = screen()
        s.vm.showSessions("claude-acp", projectId = null)
        val failed = s.vm.sessions.first { it?.ui is SessionsUi.Failed }
        assertEquals("claude-acp", failed?.agentId)
        // Nothing loaded: there is no next page to ask for.
        s.vm.moreSessions()
        assertIs<SessionsUi.Failed>(s.vm.sessions.value?.ui)

        val info = AcpSessionInfo("session-1", "/workspace", "Fix the build", null)
        val first = CompletableDeferred<String>()
        s.vm.openSession(info) { first.complete(it) }
        assertNull(s.vm.sessions.value, "the sheet closes")
        val id = first.await()
        assertEquals("Fix the build", s.graph.conversations.get(id)?.title)
        // Picked again: the chat that goes on with it, not a second one.
        s.vm.showSessions("claude-acp", projectId = null)
        val again = CompletableDeferred<String>()
        s.vm.openSession(info) { again.complete(it) }
        assertEquals(id, again.await())
        // With the sheet closed there's nothing to open.
        var late = false
        s.vm.openSession(info) { late = true }
        assertFalse(late)
    }

    @Test
    fun `an earlier session of an agent removed meanwhile opens nothing and says so once`() = runTest {
        val s = screen()
        val said = recorded(s.vm.refused)
        s.vm.saveCustom("Mine", "my-acp")
        val custom = s.until { it.agents.size == AgentCatalog.builtIn.size + 1 }.agents.last().spec.id
        s.vm.showSessions(custom, projectId = null)
        s.vm.removeCustom(custom)
        s.until { it.agents.size == AgentCatalog.builtIn.size }
        var opened = false
        s.vm.openSession(AcpSessionInfo("session-1", "/workspace", null, null)) { opened = true }
        advanceUntilIdle()
        assertNull(s.vm.sessions.value)
        assertFalse(opened)
        assertEquals(emptyList(), s.graph.externalAgents.chats.first())
        assertTrue(s.vm.refused.value)
        s.vm.refusedShown()
        // A session of an agent that's there opens, and says nothing.
        s.vm.showSessions("claude-acp", projectId = null)
        val next = CompletableDeferred<String>()
        s.vm.openSession(AcpSessionInfo("session-2", "/workspace", null, null)) { next.complete(it) }
        next.await()
        advanceUntilIdle()
        assertEquals(listOf(false, true, false), said)
    }

    private companion object {
        const val WAIT_MS = 10_000L
        const val POLL_MS = 20L
    }
}
