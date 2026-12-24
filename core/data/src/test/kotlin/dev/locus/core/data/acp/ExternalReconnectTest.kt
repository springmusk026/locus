package dev.locus.core.data.acp

import dev.locus.core.agent.ToolException
import dev.locus.core.data.acp.FakeAcpAgent.Companion.idValue
import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import dev.locus.core.data.acp.FakeAcpAgent.Companion.text
import dev.locus.core.data.attention.RunEnd
import dev.locus.core.data.attention.TurnSnapshot
import dev.locus.core.data.attention.agentTurnEnd
import dev.locus.core.data.ssh.SshRefusedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An agent over SSH whose connection drops (docs/design/external-agents.md, "When the SSH connection drops"): Locus
 * reconnects by itself, stops the program left behind first, picks the session up with session/load, merges what a cut
 * turn missed, never sends anything again by itself, and holds the foreground service from the drop to the end.
 */
class ExternalReconnectTest {
    private class Store : ExternalChatStore {
        @Volatile var transcript: ExternalTranscript? = null
        override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) {
            this.transcript = transcript
        }
        override suspend fun saveSession(chatId: String, sessionId: String?) = Unit
    }

    /**
     * The machine: each launch is a new agent (it can load sessions; its program announced), or fails while the machine
     * is [unreachable] or [refused]. [events] has each launch and each program stopped, in order.
     */
    private class Machine {
        val agents = CopyOnWriteArrayList<FakeAcpAgent>()
        val launches = CopyOnWriteArrayList<Long>()
        val events = CopyOnWriteArrayList<String>()
        @Volatile var unreachable = 0
        @Volatile var refused = false

        /** Sets agent [n] up (0: the first); by default it answers session/load at once and prompts with "Hello, world". */
        var setUp: FakeAcpAgent.(Int) -> Unit = {}

        fun sent(method: String) = agents.flatMap { it.sent(method) }
    }

    private val where = ExternalWhere.Ssh("h1", "build", "/home/me/app")
    private val spec = AgentCatalog.legacy.first { it.id == "gemini" }

    private class Chat(
        val session: ExternalAgentSession,
        val phases: List<ExternalPhase>,
        val busy: List<Boolean>,
        val snapshots: List<TurnSnapshot>,
        val switches: MutableStateFlow<Long>,
        val store: Store,
    ) {
        val state get() = session.state.value

        /** The phases since the first one [from] matches. */
        fun phasesFrom(from: (ExternalPhase) -> Boolean) = phases.dropWhile { !from(it) }

        /** The notifications agentTurnEnd gives over every state the chat went through. */
        fun ends() = snapshots.zipWithNext().mapNotNull { (a, b) -> agentTurnEnd(a, b) }
    }

    private fun TestScope.launcher(m: Machine) = object : ExternalLauncher {
        override suspend fun launch(command: String, where: ExternalWhere, scope: CoroutineScope): AcpTransport {
            m.launches += testScheduler.currentTime
            m.events += "launch"
            if (m.refused) throw SshRefusedException("SECURITY: build presented a different host key (SHA256:other) than the one the user confirmed. Not connecting. Tell the user.")
            if (m.unreachable > 0) {
                m.unreachable--
                throw ToolException("Can't reach 10.0.0.2:22 (connect timed out).")
            }
            val n = m.agents.size
            return FakeAcpAgent(scope).also { a ->
                a.loadSession = true
                a.program = RemoteProgram(PID + n, "start-$n")
                a.on["session/load"] = { buildJsonObject { } }
                m.setUp(a, n)
                m.agents += a
            }
        }

        override suspend fun stopLeft(program: RemoteProgram, where: ExternalWhere.Ssh) {
            m.events += "stop ${program.pid}"
        }
    }

    private fun TestScope.chat(m: Machine, previous: String? = null, initial: ExternalTranscript = ExternalTranscript()): Chat {
        val busy = CopyOnWriteArrayList<Boolean>()
        val switches = MutableStateFlow(0L)
        val store = Store()
        val s = ExternalAgentSession(
            chatId = "c1", spec = spec, where = where, initial = initial, sessionId = previous, launcher = launcher(m), store = store,
            files = null, parent = backgroundScope, onBusy = { busy += it }, clock = { testScheduler.currentTime }, persistDelayMs = 10,
            networkSwitches = switches, linkTimings = ExternalLinkTimings(now = { testScheduler.currentTime }),
        )
        val phases = CopyOnWriteArrayList<ExternalPhase>()
        val snapshots = CopyOnWriteArrayList<TurnSnapshot>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { s.state.map { it.phase }.distinctUntilChanged().collect { phases += it } }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { s.state.map { TurnSnapshot.of(it) }.distinctUntilChanged().collect { snapshots += it } }
        return Chat(s, phases, busy, snapshots, switches, store)
    }

    private fun userChunk(t: String) = buildJsonObject { put("sessionUpdate", "user_message_chunk"); put("content", buildJsonObject { put("type", "text"); put("text", t) }) }

    private fun tool(id: String, status: String) = buildJsonObject { put("sessionUpdate", "tool_call"); put("toolCallId", id); put("title", "Run tests"); put("kind", "execute"); put("status", status) }

    private fun promptText(o: JsonObject): String = (o.params()["prompt"] as JsonArray).joinToString("|") { it.jsonObject["text"]?.jsonPrimitive?.content.orEmpty() }

    private fun shown(t: ExternalTranscript): List<String> = t.items.map {
        when (it) {
            is ExternalItem.User -> "user: ${it.text}"
            is ExternalItem.Agent -> "agent: ${it.text}"
            is ExternalItem.Thought -> "thought: ${it.text}"
            is ExternalItem.Tool -> "tool ${it.call.id}: ${it.call.status.wire}"
            is ExternalItem.Notice -> "notice: ${it.kind}"
            is ExternalItem.Handoff -> "handoff: ${it.chatId}"
        }
    }

    /** Busy from the first hold to the end without touching zero in between, and every hold let go. */
    private fun assertHeldThrough(busy: List<Boolean>) {
        val counts = busy.runningFold(0) { n, on -> n + if (on) 1 else -1 }.drop(1)
        assertTrue(counts.dropLast(1).all { it >= 1 }, "the foreground service never let go in between: $busy")
        assertEquals(0, counts.last(), "every hold let go: $busy")
    }

    private val reconnecting = ExternalPhase.Connecting(ExternalPhase.Connecting.Step.RECONNECTING)

    /** Between the drop and the end, only "Reconnecting": no Starting, Opening the session or Offline in between. */
    private fun assertOnlyReconnecting(c: Chat, end: ExternalPhase) {
        val after = c.phasesFrom { it == reconnecting }
        assertEquals(listOf(reconnecting, end), after.take(2), c.phases.toString())
    }

    private suspend fun ExternalAgentSession.ready() = state.first { it.phase == ExternalPhase.Ready }

    private suspend fun ExternalAgentSession.reconnected() = state.first { it.reconnecting }.let { state.first { s -> !s.reconnecting } }

    private fun TestScope.settle() {
        testScheduler.advanceTimeBy(100)
        testScheduler.runCurrent()
    }

    @Test
    fun `a turn cut mid-text is picked up with session-load on the same session, what was missed merged once, nothing sent again`() = runTest {
        val m = Machine()
        m.setUp = { n ->
            if (n == 0) on["session/prompt"] = { update(text("I'll fix the impo")); awaitCancellation() }
            if (n == 1) on["session/load"] = { update(userChunk("Fix the build")); update(text("I'll fix the import now.")); update(text(" Done.")); buildJsonObject { } }
        }
        val c = chat(m)
        c.session.send("Fix the build")
        c.session.state.first { it.transcript.items.any { i -> i is ExternalItem.Agent } }
        m.agents[0].disconnect()
        val dropped = c.session.state.first { it.reconnecting }
        assertEquals(ExternalCutOff("Fix the build"), dropped.cutOff)
        assertEquals(ExternalItem.Notice.Kind.DROPPED, (dropped.transcript.items.last() as ExternalItem.Notice).kind)
        val ready = c.session.ready()
        settle()
        assertEquals(listOf("user: Fix the build", "agent: I'll fix the import now. Done.", "notice: DROPPED", "notice: RESUMED"), shown(ready.transcript))
        assertEquals(ExternalCutOff("Fix the build"), ready.cutOff, "its banner waits for the user")
        assertOnlyReconnecting(c, ExternalPhase.Ready)
        // One prompt over both connections; session/load on the same session, never session/new on the new one.
        assertEquals(listOf("Fix the build"), m.sent("session/prompt").map(::promptText))
        assertEquals(listOf("s1"), m.agents[1].sent("session/load").map { it.params()["sessionId"]!!.jsonPrimitive.content })
        assertTrue(m.agents[1].sent("session/new").isEmpty())
        // The program left behind is stopped before the new one starts.
        assertEquals(listOf("launch", "stop $PID", "launch"), m.events)
        assertHeldThrough(c.busy)
        assertEquals(listOf(RunEnd.FAILED to null), c.ends(), "nothing at the drop, one \"failed\" once it's over")
        assertEquals(ready.transcript.items, c.store.transcript?.items, "saved as merged")
    }

    @Test
    fun `attempts go at once, then after 1, 2, 4, 8, 15 and 30 s, and Locus gives up 5 minutes after the drop`() = runTest {
        val m = Machine()
        val c = chat(m)
        c.session.connect()
        c.session.ready()
        m.unreachable = Int.MAX_VALUE
        val dropAt = currentTime
        m.agents[0].disconnect()
        val gaveUp = c.session.state.first { (it.phase as? ExternalPhase.Offline)?.problem != null }
        assertEquals(ExternalProblem.SshDropped, (gaveUp.phase as ExternalPhase.Offline).problem)
        assertEquals(300_000, currentTime - dropAt)
        val seconds = listOf(0, 1, 3, 7, 15, 30, 60, 90, 120, 150, 180, 210, 240, 270).map { it * 1_000L }
        assertEquals(seconds, m.launches.drop(1).map { it - dropAt })
        assertOnlyReconnecting(c, gaveUp.phase)
        // An idle drop holds nothing and says nothing.
        assertTrue(c.busy.isEmpty(), c.busy.toString())
        assertTrue(c.ends().isEmpty(), c.ends().toString())
        advanceTimeBy(600_000)
        assertEquals(seconds.size + 1, m.launches.size, "no attempts after giving up")
    }

    @Test
    fun `a network switch ends the pause at once and starts the pauses over`() = runTest {
        val m = Machine()
        val c = chat(m)
        c.session.connect()
        c.session.ready()
        m.unreachable = 3
        val dropAt = currentTime
        m.agents[0].disconnect()
        c.session.state.first { it.reconnecting }
        advanceTimeBy(1_500)
        c.switches.value = 1
        c.session.ready()
        assertEquals(listOf(0L, 1_000L, 1_500L, 2_500L), m.launches.drop(1).map { it - dropAt })
    }

    @Test
    fun `a machine that refuses (another host key) is tried once, and not again by itself`() = runTest {
        val m = Machine()
        val c = chat(m)
        c.session.connect()
        c.session.ready()
        m.refused = true
        m.agents[0].disconnect()
        val refused = c.session.state.first { (it.phase as? ExternalPhase.Offline)?.problem != null }
        val problem = assertIs<ExternalProblem.SshFailed>((refused.phase as ExternalPhase.Offline).problem)
        assertTrue(problem.refused)
        assertTrue(problem.message.startsWith("SECURITY:"))
        advanceTimeBy(600_000)
        c.session.connectOnOpen()
        advanceTimeBy(600_000)
        assertEquals(2, m.launches.size, m.launches.toString())
    }

    @Test
    fun `a drop during initialize reconnects, and the message waiting for it goes once, on the new connection`() = runTest {
        val m = Machine()
        m.setUp = { n -> if (n == 0) on["initialize"] = { disconnect(); null } }
        val c = chat(m)
        c.session.send("Fix it")
        c.session.state.first { it.reconnecting }
        assertEquals("Fix it", c.state.queued, "still waiting: it never left the phone")
        c.session.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        settle()
        assertEquals(listOf("Fix it"), m.sent("session/prompt").map(::promptText))
        assertTrue(m.agents[1].sent("session/prompt").isNotEmpty())
        assertNull(c.state.unsent)
        assertNull(c.state.cutOff)
        assertTrue(c.phasesFrom { it == reconnecting }.drop(1).none { it is ExternalPhase.Connecting || it is ExternalPhase.Offline }, c.phases.toString())
        assertHeldThrough(c.busy)
    }

    @Test
    fun `a drop during session-load on opening reconnects to the same session, with no note and never a new session`() = runTest {
        val m = Machine()
        m.setUp = { n -> if (n == 0) on["session/load"] = { disconnect(); null } }
        val saved = ExternalTranscript().user("Hi", 1).add({ ExternalItem.Agent(it, "Hello") }, "a")
        val c = chat(m, previous = "s1", initial = saved)
        c.session.connectOnOpen()
        val ready = c.session.ready()
        assertEquals(saved.items, ready.transcript.items)
        assertTrue(m.sent("session/new").isEmpty())
        assertEquals(2, m.sent("session/load").size)
        assertOnlyReconnecting(c, ExternalPhase.Ready)
    }

    @Test
    fun `an idle drop that comes back leaves no note, holds nothing and says nothing`() = runTest {
        val m = Machine()
        val c = chat(m)
        c.session.send("Hi")
        c.session.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        settle()
        val before = c.state.transcript.items
        val busyBefore = c.busy.toList()
        m.agents[0].disconnect()
        c.session.reconnected()
        settle()
        assertEquals(ExternalPhase.Ready, c.state.phase)
        assertEquals(before, c.state.transcript.items)
        assertEquals(busyBefore, c.busy)
        assertEquals(listOf(RunEnd.DONE to "Hello, world"), c.ends(), "only the turn before")
        assertOnlyReconnecting(c, ExternalPhase.Ready)
        assertEquals(1, m.sent("session/prompt").size)
    }

    @Test
    fun `a drop before any answer keeps the turn as cut off, and nothing comes back that wasn't there`() = runTest {
        val m = Machine()
        m.setUp = { n ->
            if (n == 0) on["session/prompt"] = { awaitCancellation() }
            if (n == 1) on["session/load"] = { update(userChunk("Fix the build")); buildJsonObject { } }
        }
        val c = chat(m)
        c.session.send("Fix the build")
        c.session.state.first { it.working }
        settle() // The prompt is on its way before what follows.
        m.agents[0].disconnect()
        val ready = c.session.ready()
        assertEquals(listOf("user: Fix the build", "notice: DROPPED", "notice: RESUMED"), shown(ready.transcript))
        assertFalse((ready.transcript.items[0] as ExternalItem.User).notSent, "after a silent drop Locus can't say it didn't reach the agent")
        assertNull(ready.unsent)
        assertEquals(ExternalCutOff("Fix the build"), ready.cutOff)
        assertEquals(1, m.sent("session/prompt").size)
        assertHeldThrough(c.busy)
    }

    @Test
    fun `a drop mid-tool updates the tool call in place and adds what came after`() = runTest {
        val m = Machine()
        m.setUp = { n ->
            if (n == 0) on["session/prompt"] = { update(tool("t1", "in_progress")); awaitCancellation() }
            if (n == 1) {
                on["session/load"] = {
                    update(userChunk("Run the tests"))
                    update(tool("t1", "completed"))
                    update(text("All 12 pass."))
                    buildJsonObject { }
                }
            }
        }
        val c = chat(m)
        c.session.send("Run the tests")
        c.session.state.first { it.transcript.items.any { i -> i is ExternalItem.Tool } }
        m.agents[0].disconnect()
        c.session.state.first { it.reconnecting }
        assertEquals(AcpToolStatus.FAILED, c.state.transcript.items.filterIsInstance<ExternalItem.Tool>().single().call.status, "settled at the drop")
        val ready = c.session.ready()
        assertEquals(listOf("user: Run the tests", "tool t1: completed", "notice: DROPPED", "agent: All 12 pass.", "notice: RESUMED"), shown(ready.transcript))
    }

    private val permissionParams = buildJsonObject {
        put("sessionId", "s1")
        put("toolCall", buildJsonObject { put("toolCallId", "t1"); put("title", "Delete the build folder"); put("kind", "delete") })
        put("options", buildJsonArray { add(buildJsonObject { put("optionId", "yes"); put("name", "Allow"); put("kind", "allow_once") }) })
    }

    @Test
    fun `a permission open at the drop goes at once, a late answer sends nothing, and asked again it's a new card`() = runTest {
        val m = Machine()
        val scope = backgroundScope
        m.setUp = { n ->
            on["session/prompt"] = {
                scope.launch { call(7, "session/request_permission", permissionParams) }
                awaitCancellation()
            }
        }
        val c = chat(m)
        c.session.send("Clean up")
        val asked = c.session.state.first { it.permissions.isNotEmpty() }.permissions.single()
        m.agents[0].disconnect()
        val dropped = c.session.state.first { it.reconnecting }
        assertTrue(dropped.permissions.isEmpty(), "gone from the chat and the needs-you list at the drop")
        assertFalse(c.session.answer(asked.id, "yes"), "a late tap sends nothing")
        c.session.ready()
        settle()
        // The new connection never saw the old question or any answer to it.
        assertEquals(listOf("initialize", "session/load"), m.agents[1].received.map { (it["method"] as JsonPrimitive).content })
        c.session.send("Try again")
        val again = c.session.state.first { it.permissions.isNotEmpty() }.permissions.single()
        assertNotEquals(asked.id, again.id)
        assertTrue(c.session.answer(again.id, "yes"))
        settle()
        assertTrue(m.agents[1].received.any { it["method"] == null && it["id"]?.jsonPrimitive?.content == "7" })
    }

    @Test
    fun `a question open at the drop goes at once and a late answer sends nothing`() = runTest {
        val m = Machine()
        val scope = backgroundScope
        val question = buildJsonObject {
            put("sessionId", "s1"); put("mode", "form"); put("message", "Which database?")
            put("requestedSchema", buildJsonObject { put("type", "object"); put("properties", buildJsonObject { put("db", buildJsonObject { put("type", "string") }) }) })
        }
        m.setUp = { n -> if (n == 0) on["session/prompt"] = { scope.launch { call(9, "elicitation/create", question) }; awaitCancellation() } }
        val c = chat(m)
        c.session.send("Set up the database")
        val asked = c.session.state.first { it.questions.any { q -> q.waiting } }.questions.single()
        m.agents[0].disconnect()
        assertTrue(c.session.state.first { it.reconnecting }.questions.none { it.waiting })
        assertFalse(c.session.answerQuestion(asked.id, AcpElicitAnswer.Decline))
        c.session.ready()
        settle()
        assertEquals(listOf("initialize", "session/load"), m.agents[1].received.map { (it["method"] as JsonPrimitive).content })
    }

    @Test
    fun `messages queued behind a cut turn are held, never sent by themselves`() = runTest {
        val m = Machine()
        m.setUp = { n -> if (n == 0) on["session/prompt"] = { awaitCancellation() } }
        val c = chat(m)
        c.session.send("Fix the build")
        c.session.state.first { it.working }
        settle() // The prompt is on its way before what follows.
        c.session.send("and the docs")
        m.agents[0].disconnect()
        val ready = c.session.ready()
        settle()
        assertEquals(listOf("and the docs"), ready.queue.map { it.text })
        assertTrue(ready.queueHeld)
        assertEquals(1, m.sent("session/prompt").size)
    }

    @Test
    fun `a turn the user was stopping gets Stopped, not cut off, and holds nothing more`() = runTest {
        val m = Machine()
        m.setUp = { n -> if (n == 0) { on["session/prompt"] = { awaitCancellation() }; on["session/cancel"] = { null } } }
        val c = chat(m)
        c.session.send("Fix the build")
        c.session.state.first { it.working }
        settle() // The prompt is on its way before what follows.
        c.session.stop()
        c.session.state.first { (it.phase as? ExternalPhase.Working)?.stopping == true }
        m.agents[0].disconnect()
        val ready = c.session.ready()
        settle()
        assertEquals(listOf("user: Fix the build", "notice: STOPPED"), shown(ready.transcript))
        assertNull(ready.cutOff)
        assertEquals(listOf(true, false), c.busy)
        assertTrue(c.ends().isEmpty(), "the user stopped it")
    }

    @Test
    fun `a drop during the reconnect itself is one more try, and its program is stopped too`() = runTest {
        val m = Machine()
        m.setUp = { n ->
            if (n == 0) on["session/prompt"] = { awaitCancellation() }
            if (n == 1) on["initialize"] = { disconnect(); null }
        }
        val c = chat(m)
        c.session.send("Fix the build")
        c.session.state.first { it.working }
        settle() // The prompt is on its way before what follows.
        m.agents[0].disconnect()
        c.session.ready()
        assertEquals(listOf("launch", "stop $PID", "launch", "stop ${PID + 1}", "launch"), m.events)
        assertOnlyReconnecting(c, ExternalPhase.Ready)
        assertHeldThrough(c.busy)
        assertEquals(1, c.ends().size)
    }

    @Test
    fun `Cancel while reconnecting stops it as giving up does, the waiting message not sent and the queue held`() = runTest {
        val m = Machine()
        m.setUp = { n -> if (n == 0) on["session/prompt"] = { awaitCancellation() } }
        val c = chat(m)
        c.session.send("Fix the build")
        c.session.state.first { it.working }
        settle() // The prompt is on its way before what follows.
        c.session.send("and the docs")
        m.unreachable = Int.MAX_VALUE
        m.agents[0].disconnect()
        c.session.state.first { it.reconnecting }
        advanceTimeBy(5_000)
        c.session.stop()
        val stopped = c.session.state.first { it.phase is ExternalPhase.Offline }
        assertEquals(ExternalProblem.SshDropped, (stopped.phase as ExternalPhase.Offline).problem)
        assertTrue(stopped.queueHeld)
        val tries = m.launches.size
        advanceTimeBy(600_000)
        assertEquals(tries, m.launches.size)
        assertHeldThrough(c.busy)
        assertEquals(1, m.sent("session/prompt").size)
    }

    @Test
    fun `a message sent while reconnecting waits, holds Locus in the foreground, and goes once the session is open`() = runTest {
        val m = Machine()
        val c = chat(m)
        c.session.connect()
        c.session.ready()
        m.unreachable = 2
        m.agents[0].disconnect()
        c.session.state.first { it.reconnecting }
        c.session.send("Are you there?")
        assertEquals("Are you there?", c.state.queued)
        assertEquals(listOf(true), c.busy)
        c.session.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        settle()
        assertEquals(listOf("Are you there?"), m.sent("session/prompt").map(::promptText))
        assertHeldThrough(c.busy)
    }

    @Test
    fun `given up, a message that waited isn't sent and a cut turn says so once`() = runTest {
        val m = Machine()
        m.setUp = { n -> if (n == 0) on["session/prompt"] = { awaitCancellation() } }
        val c = chat(m)
        c.session.send("Fix the build")
        c.session.state.first { it.working }
        settle() // The prompt is on its way before what follows.
        m.unreachable = Int.MAX_VALUE
        m.agents[0].disconnect()
        val gaveUp = c.session.state.first { (it.phase as? ExternalPhase.Offline)?.problem != null }
        assertEquals(ExternalProblem.SshDropped, (gaveUp.phase as ExternalPhase.Offline).problem)
        assertEquals(ExternalCutOff("Fix the build"), gaveUp.cutOff)
        assertHeldThrough(c.busy)
        assertEquals(listOf(RunEnd.FAILED to null), c.ends())
        // Opened again, it reconnects by itself and picks up what was missed then.
        m.unreachable = 0
        m.setUp = { n -> on["session/load"] = { update(userChunk("Fix the build")); update(text("Fixed.")); buildJsonObject { } } }
        c.session.connectOnOpen()
        val ready = c.session.ready()
        assertEquals(listOf("user: Fix the build", "notice: DROPPED", "agent: Fixed.", "notice: RESUMED"), shown(ready.transcript))
        assertEquals(1, m.sent("session/prompt").size)
    }

    @Test
    fun `leaving the chat stops an idle reconnect at once, but one with a cut turn picks it up first`() = runTest {
        val idle = Machine()
        val a = chat(idle)
        a.session.connect()
        a.session.ready()
        idle.unreachable = Int.MAX_VALUE
        idle.agents[0].disconnect()
        a.session.state.first { it.reconnecting }
        a.session.leaving()
        a.session.state.first { it.phase is ExternalPhase.Offline }
        val tries = idle.launches.size
        advanceTimeBy(600_000)
        assertEquals(tries, idle.launches.size)

        val cut = Machine()
        cut.setUp = { n -> if (n == 0) on["session/prompt"] = { awaitCancellation() } }
        val b = chat(cut)
        b.session.send("Fix the build")
        b.session.state.first { it.working }
        cut.agents[0].disconnect()
        b.session.state.first { it.reconnecting }
        b.session.leaving()
        val ready = b.session.ready()
        assertEquals(ExternalItem.Notice.Kind.RESUMED, (ready.transcript.items.last() as ExternalItem.Notice).kind)
    }

    @Test
    fun `dispose while reconnecting lets the foreground service go`() = runTest {
        val m = Machine()
        m.setUp = { n -> if (n == 0) on["session/prompt"] = { awaitCancellation() } }
        val c = chat(m)
        c.session.send("Fix the build")
        c.session.state.first { it.working }
        settle() // The prompt is on its way before what follows.
        m.unreachable = Int.MAX_VALUE
        m.agents[0].disconnect()
        c.session.state.first { it.reconnecting }
        advanceTimeBy(2_000)
        c.session.dispose()
        assertHeldThrough(c.busy)
    }

    @Test
    fun `Reconnect while reconnecting starts over from the first try`() = runTest {
        val m = Machine()
        val c = chat(m)
        c.session.connect()
        c.session.ready()
        m.unreachable = Int.MAX_VALUE
        val dropAt = currentTime
        m.agents[0].disconnect()
        c.session.state.first { it.reconnecting }
        advanceTimeBy(10_000)
        c.session.reconnect()
        advanceTimeBy(3_500)
        assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L, 10_000L, 11_000L, 13_000L), m.launches.drop(1).map { it - dropAt })
        assertTrue(c.state.reconnecting)
    }

    private fun FakeAcpAgent.activeWriter(id: kotlinx.serialization.json.JsonElement) =
        error(id, -32600, "Thread is in use by another process", buildJsonObject { put("reason", "thread_active_writer") })

    @Test
    fun `Codex still seeing the old program is one more try, and never a new session`() = runTest {
        val m = Machine()
        m.setUp = { n ->
            if (n == 0) on["session/prompt"] = { awaitCancellation() }
            if (n == 1) on["session/load"] = { activeWriter(sent("session/load").last().idValue); null }
        }
        val c = chat(m)
        c.session.send("Fix the build")
        c.session.state.first { it.working }
        settle() // The prompt is on its way before what follows.
        m.agents[0].disconnect()
        c.session.ready()
        assertEquals(3, m.agents.size)
        assertEquals(1, m.sent("session/new").size, "only the first connection's")
        assertOnlyReconnecting(c, ExternalPhase.Ready)
    }

    @Test
    fun `opening a chat whose session another process holds shows the agent's words, never a new session`() = runTest {
        val m = Machine()
        m.setUp = { _ -> on["session/load"] = { activeWriter(sent("session/load").last().idValue); null } }
        val saved = ExternalTranscript().user("Hi", 1).add({ ExternalItem.Agent(it, "Hello") }, "a")
        val c = chat(m, previous = "s1", initial = saved)
        c.session.connectOnOpen()
        val failed = c.session.state.first { (it.phase as? ExternalPhase.Offline)?.problem != null }
        val problem = assertIs<ExternalProblem.Failed>((failed.phase as ExternalPhase.Offline).problem)
        assertEquals("Thread is in use by another process", problem.message)
        assertTrue(m.sent("session/new").isEmpty())
        assertEquals(saved.items, failed.transcript.items)
    }

    @Test
    fun `a session-load the agent refuses after a drop is the problem, unless nothing was ever sent here`() = runTest {
        val m = Machine()
        m.setUp = { n ->
            if (n == 0) on["session/prompt"] = { awaitCancellation() }
            if (n == 1) on["session/load"] = { error(sent("session/load").last().idValue, -32603, "Session not found"); null }
        }
        val c = chat(m)
        c.session.send("Fix the build")
        c.session.state.first { it.working }
        settle() // The prompt is on its way before what follows.
        m.agents[0].disconnect()
        val failed = c.session.state.first { (it.phase as? ExternalPhase.Offline)?.problem != null }
        assertEquals(ExternalProblem.Failed("Session not found"), (failed.phase as ExternalPhase.Offline).problem)
        assertEquals(1, m.sent("session/new").size)
        assertHeldThrough(c.busy)

        // Nothing sent in this chat: nothing to lose, a new session it is.
        val empty = Machine()
        empty.setUp = { n -> if (n == 1) on["session/load"] = { error(sent("session/load").last().idValue, -32603, "Session not found"); null } }
        val e = chat(empty)
        e.session.connect()
        e.session.ready()
        empty.agents[0].disconnect()
        e.session.reconnected()
        assertEquals(ExternalPhase.Ready, e.state.phase)
        assertEquals(2, empty.sent("session/new").size)
    }

    private fun FakeAcpAgent.caps(load: Boolean, resume: Boolean) {
        on["initialize"] = {
            buildJsonObject {
                put("protocolVersion", 1)
                put(
                    "agentCapabilities",
                    buildJsonObject {
                        put("loadSession", load)
                        if (resume) put("sessionCapabilities", buildJsonObject { put("resume", buildJsonObject { }) })
                    },
                )
            }
        }
        on["session/resume"] = { buildJsonObject { } }
    }

    @Test
    fun `an agent that can only resume picks the cut turn's session up and says it can't send what was missed`() = runTest {
        val m = Machine()
        m.setUp = { n ->
            caps(load = false, resume = true)
            if (n == 0) on["session/prompt"] = { awaitCancellation() }
        }
        val c = chat(m)
        c.session.send("Fix the build")
        c.session.state.first { it.working }
        settle() // The prompt is on its way before what follows.
        m.agents[0].disconnect()
        val ready = c.session.ready()
        assertEquals(listOf("user: Fix the build", "notice: DROPPED", "notice: RESUMED_WITHOUT_MISSED"), shown(ready.transcript))
        assertEquals(1, m.agents[1].sent("session/resume").size)
    }

    @Test
    fun `an agent with both uses session-load after a cut turn and session-resume after an idle drop`() = runTest {
        val m = Machine()
        m.setUp = { n ->
            caps(load = true, resume = true)
            if (n == 0) on["session/prompt"] = { awaitCancellation() }
        }
        val c = chat(m)
        c.session.send("Fix the build")
        c.session.state.first { it.working }
        settle() // The prompt is on its way before what follows.
        m.agents[0].disconnect()
        c.session.ready()
        assertEquals(1, m.agents[1].sent("session/load").size)
        assertTrue(m.agents[1].sent("session/resume").isEmpty())
        m.agents[1].disconnect()
        c.session.reconnected()
        assertEquals(1, m.agents[2].sent("session/resume").size)
        assertTrue(m.agents[2].sent("session/load").isEmpty())
    }

    @Test
    fun `Send again sends the cut turn's message as a new one, and any new message clears the banner`() = runTest {
        val m = Machine()
        m.setUp = { n -> if (n == 0) on["session/prompt"] = { awaitCancellation() } }
        val c = chat(m)
        c.session.send("Fix the build")
        c.session.state.first { it.working }
        settle() // The prompt is on its way before what follows.
        m.agents[0].disconnect()
        c.session.ready()
        c.session.sendAgain()
        c.session.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.last() is ExternalItem.Agent }
        assertNull(c.state.cutOff)
        assertEquals(listOf("Fix the build", "Fix the build"), c.state.transcript.items.filterIsInstance<ExternalItem.User>().map { it.text })
        assertEquals(listOf("Fix the build", "Fix the build"), m.sent("session/prompt").map(::promptText))
    }

    @Test
    fun `the link watch cuts a turn's dead link and Locus reconnects`() = runTest {
        val m = Machine()
        m.setUp = { n -> if (n == 0) { answering = null; on["session/prompt"] = { awaitCancellation() } } }
        val c = chat(m)
        c.session.send("Fix the build")
        c.session.state.first { it.working }
        val since = currentTime
        c.session.ready()
        assertEquals(listOf(ExternalLinkWatch.SILENT), m.agents[0].drops)
        // 45 s of silence and two unanswered checks of 20 s.
        assertTrue(currentTime - since >= 85_000, "${currentTime - since}")
        assertEquals(ExternalCutOff("Fix the build"), c.state.cutOff)
    }

    @Test
    fun `Reconnect tapped twice while an attempt hangs leaves one agent running`() = runTest {
        val m = Machine()
        m.setUp = { n -> if (n == 1) on["initialize"] = { awaitCancellation() } }
        val c = chat(m)
        c.session.connect()
        c.session.ready()
        m.agents[0].disconnect()
        c.session.state.first { it.reconnecting }
        settle()
        c.session.reconnect()
        c.session.reconnect()
        settle()
        assertEquals(ExternalPhase.Ready, c.state.phase)
        assertEquals(1, m.agents.count { !it.closed && it.end == null }, "one agent is left: ${m.events}")
        advanceTimeBy(600_000)
        assertEquals(ExternalPhase.Ready, c.state.phase)
    }

    @Test
    fun `a prompt whose write fails before the drop is known is cut off once, never also unsent`() = runTest {
        val m = Machine()
        val c = chat(m)
        c.session.connect()
        c.session.ready()
        m.agents[0].failWrites = true
        c.session.send("Fix the build")
        c.session.reconnected()
        settle()
        assertNull(c.state.unsent)
        assertEquals(ExternalCutOff("Fix the build"), c.state.cutOff)
        assertTrue(m.sent("session/prompt").isEmpty())
        assertHeldThrough(c.busy)
    }

    private companion object {
        const val PID = 4_000L
    }
}
