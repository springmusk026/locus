package dev.locus.core.data.acp

import dev.locus.core.data.repository.ConversationRepository.Adoption
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Part
import dev.locus.core.model.ProjectRemote
import dev.locus.core.model.SshHost
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** A chat's place on a machine without a project linked to it (docs/design/external-agents.md, "Where an agent runs"). */
class AgentPlaceTest {
    private val settings = AppSettings(sshHosts = listOf(SshHost(id = "h1", alias = "studio", host = "10.0.0.2", user = "sam")))

    @Test
    fun `a folder is absolute and plain, and never the whole disk`() {
        assertEquals("/home/sam/app", AgentPlace.cleanFolder("/home/sam/app/"))
        assertEquals("/home/sam", AgentPlace.cleanFolder("/home//sam"))
        for (bad in listOf("", "/", "//", "app", "~/app", "/home/../etc", "/home/./sam", "/home/a\nb")) assertNull(AgentPlace.cleanFolder(bad), bad)
    }

    @Test
    fun `a chat starts on a machine in the folder picked, with no project`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val id = g.externalAgents.create("claude-acp", projectId = null, hostId = "h1", folder = "/home/sam/app/")
        assertEquals(ExternalWhere.Ssh("h1", "studio", "/home/sam/app"), g.externalAgents.open(id)?.where)
        assertEquals("/home/sam/app", g.externalAgents.chats.first().single().cwd)
    }

    @Test
    fun `no folder, a bad one or a machine that's gone is refused`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        assertFailsWith<AgentRefusedException> { g.externalAgents.create("claude-acp", null, "h1") }
        assertFailsWith<AgentRefusedException> { g.externalAgents.create("claude-acp", null, "h1", folder = "/") }
        assertFailsWith<AgentRefusedException> { g.externalAgents.create("claude-acp", null, "gone", folder = "/home/sam") }
        val chat = g.conversations.create("p").id
        assertEquals(Adoption.REFUSED, g.externalAgents.adopt(chat, "claude-acp", "h1"))
        assertEquals(Adoption.ADOPTED, g.externalAgents.adopt(chat, "claude-acp", "h1", "/home/sam"))
    }

    @Test
    fun `a linked project keeps its own folder, and can use another on any machine`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val project = g.projects.create("garden")!!
        g.settingsRepository.setProjectRemote(project.id, ProjectRemote("h1", "/home/sam/garden"))
        assertEquals("/home/sam/garden", g.externalAgents.open(g.externalAgents.create("claude-acp", project.id, "h1"))?.where?.cwd)
        assertEquals("/home/sam/other", g.externalAgents.open(g.externalAgents.create("claude-acp", project.id, "h1", folder = "/home/sam/other"))?.where?.cwd)
    }

    @Test
    fun `an earlier session of a machine chat opens in that chat's folder`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val id = g.externalAgents.create("claude-acp", null, "h1", folder = "/home/sam/app")
        val next = g.externalAgents.openSession(id, "session-2", "Earlier")!!
        assertNotEquals(id, next)
        assertEquals("/home/sam/app", g.externalAgents.open(next)?.where?.cwd)
    }

    @Test
    fun `a removed machine's chat still opens, with no name for the machine`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val id = g.externalAgents.create("claude-acp", null, "h1", folder = "/home/sam/app")
        g.settingsRepository.deleteSshHost("h1")
        assertEquals("", assertIs<ExternalWhere.Ssh>(g.externalAgents.open(id)?.where).hostLabel)
    }

    @Test
    fun `home's message with files waits for its machine chat to send it, once`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val file = Part.Attachment("notes.txt", "text/plain", "/tmp/notes.txt", "inbox/notes.txt", 3)
        val id = g.externalAgents.startWith("claude-acp", " read this ", listOf(file), AgentPlace("h1", "/home/sam/app"))
        assertEquals(ExternalAgents.FirstMessage("read this", listOf(file)), g.externalAgents.takeFirst(id))
        assertNull(g.externalAgents.takeFirst(id))
    }
}
