package dev.locus.core.data.acp

import dev.locus.core.agent.ToolException
import dev.locus.core.data.remote.RemoteHarness
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.VaultUnavailableException
import dev.locus.core.model.CustomAgent
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Continue on…" ([AgentMoves]) with the real data layer against a test SSH server: a project's chat goes from the phone
 * to the machine and back, and each way it can fail leaves the old chat as it was. The agents are scripted.
 */
class AgentMovesTest {
    private val h = RemoteHarness()
    private val g get() = h.graph
    private val agents = CopyOnWriteArrayList<Pair<FakeAcpAgent, ExternalWhere>>()

    /** What the old machine says when it's asked whether the agent is gone. */
    @Volatile private var gone: suspend () -> Boolean = { true }
    private lateinit var moves: AgentMoves

    @Before
    fun setUp() = runBlocking {
        h.setUp()
        h.link()
        // A program every machine has, so the look at it there finds it.
        g.settingsRepository.putCustomAgent(CustomAgent("fake-agent", "Fake", "sh"))
        g.externalAgents.launcher = object : ExternalLauncher {
            override suspend fun launch(command: String, where: ExternalWhere, scope: CoroutineScope) = FakeAcpAgent(scope).also { agents += it to where }
            override suspend fun stopAll(chatId: String, program: RemoteProgram?, where: ExternalWhere.Ssh) = gone()
        }
        moves = moves(g.secrets)
    }

    private fun moves(secrets: SecretStore) =
        AgentMoves(g.externalAgents, g.settingsRepository, g.projects, secrets, g.remote, g.ssh, dev.locus.core.data.agent.ExternalRuns(g.context), h.scope)

    @After
    fun tearDown() = h.close()

    private val there = AgentPlace("h1", null)

    /** A chat on the phone (or at [place]) where the agent has answered "Build it". */
    private suspend fun chat(place: AgentPlace = AgentPlace.PHONE): ExternalAgentSession {
        val id = g.externalAgents.create("fake-agent", h.project.id, place.hostId, folder = place.folder)
        val s = assertNotNull(g.externalAgents.open(id))
        s.send("Build it")
        s.until { it.phase == ExternalPhase.Ready && it.transcript.items.lastOrNull() is ExternalItem.Agent }
        return s
    }

    private suspend fun ExternalAgentSession.until(check: (ExternalChatState) -> Boolean) = withTimeout(LIMIT) { state.first(check) }

    private suspend fun move(chatId: String, request: AgentMoves.Request): MoveRun {
        moves.start(chatId, request)
        return withTimeout(LIMIT) { moves.runs.first { it[chatId]?.running == false } }.getValue(chatId)
    }

    private suspend fun chats() = g.externalAgents.chats.first().size

    private fun prompts(a: FakeAcpAgent) = a.sent("session/prompt").map { it["params"]!!.jsonObject["prompt"]!!.jsonArray.toString() }

    /** The failed move changed nothing the user has: one chat, its transcript as it was, and it works on. */
    private suspend fun assertAsBefore(s: ExternalAgentSession, items: List<ExternalItem>) {
        assertEquals(1, chats())
        assertEquals(items, s.state.value.transcript.items)
        s.send("Go on")
        s.until { it.phase == ExternalPhase.Ready && it.transcript.items.count { i -> i is ExternalItem.Agent } == 2 }
    }

    @Test
    fun `from the phone to the project's machine, with the files, a note and links both ways`() = runBlocking {
        h.phone(".env").writeText("KEY=1")
        h.phone("late.txt").writeText("written after the link\n")
        val s = chat()
        val plan = assertNotNull(moves.plan(s.chatId, there))
        assertEquals(MoveFiles.SYNC_UP, plan.files)
        assertTrue(plan.secrets.any { ".env" in it })
        assertFalse(h.machine("late.txt").exists(), "looking changes nothing")

        val run = move(s.chatId, AgentMoves.Request(there, plan.note + "\nMind the cart."))
        val id = assertNotNull(run.chatId, "${run.problem}")
        assertTrue(agents.first().first.closed, "the old agent is stopped")
        assertEquals("written after the link\n", h.machine("late.txt").readText())
        assertFalse(h.machine(".env").exists())
        val to = s.state.value.transcript.items.last() as ExternalItem.Handoff
        assertEquals(listOf(id, "build", false), listOf(to.chatId, to.machine, to.from))
        // The old chat, opened again, doesn't start its agent by itself.
        val started = agents.size
        s.connectOnOpen()
        assertEquals(started, agents.size)

        val next = assertNotNull(g.externalAgents.open(id))
        assertEquals("h1", (next.where as ExternalWhere.Ssh).hostId)
        val from = next.state.value.transcript.items.single() as ExternalItem.Handoff
        assertEquals(s.chatId, from.chatId)
        assertTrue(from.note.endsWith("Mind the cart."))
        next.send("Add the cart")
        next.until { it.phase == ExternalPhase.Ready && it.transcript.items.last() is ExternalItem.Agent }
        next.send("And tests")
        next.until { it.phase == ExternalPhase.Ready && it.transcript.items.count { i -> i is ExternalItem.Agent } == 2 }
        val asked = prompts(agents.last().first)
        assertEquals(listOf(true, false), asked.map { "Mind the cart." in it }, "the note goes once, with the first message")
        assertTrue("Add the cart" in asked.first())
        // What is on the disk, for the next start of Locus.
        val saved = assertNotNull(g.database.externalAgentChatDao.get(s.chatId))
        assertEquals(id, (ExternalTranscript.decode(saved.transcript).items.last() as ExternalItem.Handoff).chatId)
    }

    @Test
    fun `with the saved keys unreadable no note is made or sent`() = runBlocking {
        val s = chat()
        val items = s.state.value.transcript.items
        moves = moves(TestGraph(h.scope, vault = ClosedVault).secrets)
        assertFailsWith<VaultUnavailableException> { moves.plan(s.chatId, there) }
        assertIs<MoveProblem.Failed>(move(s.chatId, AgentMoves.Request(there, "note")).problem)
        assertAsBefore(s, items)
    }

    @Test
    fun `an agent missing there, or a folder that's gone, stops before anything changed`() = runBlocking {
        val s = chat()
        val items = s.state.value.transcript.items
        g.settingsRepository.putCustomAgent(CustomAgent("fake-agent", "Fake", "no-such-agent-here"))
        assertEquals(MoveProblem.NotReady, move(s.chatId, AgentMoves.Request(there, "note")).problem)
        g.settingsRepository.putCustomAgent(CustomAgent("fake-agent", "Fake", "sh"))
        assertEquals(MoveProblem.Target(null), move(s.chatId, AgentMoves.Request(AgentPlace("h1", "/no/such/folder"), "note")).problem)
        assertFalse(agents.single().first.closed, "the old agent wasn't touched")
        assertAsBefore(s, items)
    }

    @Test
    fun `files changed in both places stop it until the user says to go on`() = runBlocking {
        val s = chat()
        g.remote.syncOnce(h.project.id, h.project.folder, up = true)
        h.phone("a.txt").writeText("phone\n")
        h.machine("a.txt").writeText("machine, longer\n")
        val items = s.state.value.transcript.items
        val request = AgentMoves.Request(there, "note")
        val problem = assertIs<MoveProblem.Files>(move(s.chatId, request).problem)
        assertEquals(listOf("a.txt"), problem.conflicts)
        assertEquals("machine, longer\n", h.machine("a.txt").readText())
        assertAsBefore(s, items)
        assertNotNull(move(s.chatId, request.copy(filesDiffer = true)).chatId)
        assertEquals("machine, longer\n", h.machine("a.txt").readText())
    }

    @Test
    fun `an old agent that doesn't stop, or can't be asked, keeps the chat where it is`() = runBlocking {
        val s = chat(there)
        val items = s.state.value.transcript.items
        val folder = File(h.sshHome, "other").apply { mkdirs() }.path
        val request = AgentMoves.Request(AgentPlace("h1", folder), "note")
        gone = { false }
        assertEquals(MoveProblem.StillThere, move(s.chatId, request).problem)
        assertEquals(MoveProblem.StillThere, move(s.chatId, request.copy(oldMayRun = true)).problem, "a machine that answers is believed")
        gone = { throw ToolException("no route") }
        assertEquals(MoveProblem.OldAway("no route"), move(s.chatId, request).problem)
        assertAsBefore(s, items)
        // The user goes on knowing it: both chats say so.
        val id = assertNotNull(move(s.chatId, request.copy(oldMayRun = true)).chatId)
        assertTrue((s.state.value.transcript.items.last() as ExternalItem.Handoff).mayStillRun)
        val next = assertNotNull(g.externalAgents.open(id))
        assertTrue((next.state.value.transcript.items.single() as ExternalItem.Handoff).mayStillRun)
    }

    @Test
    fun `cancelled partway, the chat is as it was`() = runBlocking {
        val s = chat(there)
        val items = s.state.value.transcript.items
        val asked = CompletableDeferred<Unit>()
        gone = { asked.complete(Unit); awaitCancellation() }
        val folder = File(h.sshHome, "other").apply { mkdirs() }.path
        moves.start(s.chatId, AgentMoves.Request(AgentPlace("h1", folder), "note"))
        withTimeout(LIMIT) { asked.await() }
        moves.cancel(s.chatId)
        withTimeout(LIMIT) { moves.runs.first { s.chatId !in it } }
        assertAsBefore(s, items)
        assertNull(moves.runs.value[s.chatId])
    }

    @Test
    fun `a message whose files are still uploading keeps the chat where it is until it has gone`() = runBlocking<Unit> {
        val s = chat()
        val uploaded = CompletableDeferred<Unit>()
        s.sends.offer(files = true) { uploaded.await(); s.send("And the logo") }
        assertEquals(MoveProblem.Sending, move(s.chatId, AgentMoves.Request(there, "note")).problem)
        assertFalse(agents.single().first.closed, "the old agent wasn't touched")
        uploaded.complete(Unit)
        s.until { it.phase == ExternalPhase.Ready && it.transcript.items.count { i -> i is ExternalItem.Agent } == 2 }
        withTimeout(LIMIT) { s.sends.idle() }
        assertNotNull(move(s.chatId, AgentMoves.Request(there, "note")).chatId)
    }

    @Test
    fun `a message sent while the chat goes on elsewhere isn't sent, starts no agent and holds nothing`() = runBlocking<Unit> {
        val s = chat(there)
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        gone = { asked.complete(Unit); answer.await(); true }
        moves.start(s.chatId, AgentMoves.Request(AgentPlace("h1", File(h.sshHome, "other").apply { mkdirs() }.path), "note"))
        withTimeout(LIMIT) { asked.await() }
        s.send("One more thing")
        val kept = s.until { it.unsent != null }
        assertEquals("One more thing" to null, kept.unsent?.text to kept.queued)
        assertTrue(kept.idle, "nothing waits for an agent that doesn't start")
        // Another one, its file uploaded only once the chat has gone on.
        val uploaded = CompletableDeferred<Unit>()
        s.sends.offer(files = true) { uploaded.await(); s.send("With a picture") }
        val started = agents.size
        answer.complete(Unit)
        withTimeout(LIMIT) { moves.runs.first { it[s.chatId]?.running == false } }
        assertNotNull(moves.runs.value.getValue(s.chatId).chatId)
        uploaded.complete(Unit)
        withTimeout(LIMIT) { s.sends.idle() }
        val after = s.until { "With a picture" in it.unsent?.text.orEmpty() }
        assertTrue(after.idle)
        s.connectOnOpen()
        assertEquals(started, agents.size, "the old agent doesn't start again")
        // Written here now, the user means this chat: it goes, to its own agent.
        s.send("Here after all")
        s.until { it.phase == ExternalPhase.Ready && it.transcript.items.last() is ExternalItem.Agent }
        assertEquals(started + 1, agents.size)
    }

    @Test
    fun `the place the chat is at already is refused`() = runBlocking {
        val s = chat(there)
        assertIs<MoveProblem.Target>(move(s.chatId, AgentMoves.Request(there, "note")).problem)
        assertEquals(1, chats())
    }

    @Test
    fun `a machine's files come to the phone by the same sync`() = runBlocking {
        g.remote.syncOnce(h.project.id, h.project.folder, up = true)
        h.machine("new.txt").writeText("made there\n")
        g.remote.syncOnce(h.project.id, h.project.folder, up = false)
        assertEquals("made there\n", h.phone("new.txt").readText())
    }

    private companion object {
        const val LIMIT = 40_000L
    }
}
