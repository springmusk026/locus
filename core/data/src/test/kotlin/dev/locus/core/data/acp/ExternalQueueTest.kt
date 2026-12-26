package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import dev.locus.core.data.acp.FakeAcpAgent.Companion.text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Messages sent while a coding agent works (docs/design/external-agents.md, "Queued messages"): queued, sent as one
 * prompt at end_turn, held after anything else, steered with Send now where the agent takes it, kept across a restart.
 */
class ExternalQueueTest {
    private class Store : ExternalChatStore {
        var transcript: ExternalTranscript? = null
        val queues = mutableListOf<List<ExternalQueued>>()
        override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) {
            this.transcript = transcript
        }
        override suspend fun saveSession(chatId: String, sessionId: String?) = Unit
        override suspend fun saveQueue(chatId: String, queue: List<ExternalQueued>) {
            queues += queue
        }
    }

    private val gemini = AgentCatalog.legacy.first { it.id == "gemini" }
    private val kiro = AgentCatalog.find("kiro", emptyList())!!

    /** An agent whose turns end only when the test says how (a stop reason per turn), each prompt's text recorded. */
    private class Turns {
        val ends = Channel<String>(Channel.UNLIMITED)
        val prompts = mutableListOf<String>()
    }

    private val notes = dev.locus.core.data.agent.UndoNotes()

    private fun TestScope.session(
        agents: MutableList<FakeAcpAgent>,
        turns: Turns,
        store: Store = Store(),
        spec: ExternalAgentSpec = gemini,
        busy: MutableList<Boolean> = mutableListOf(),
        initialQueue: List<ExternalQueued> = emptyList(),
        initial: ExternalTranscript = ExternalTranscript(),
        configure: (FakeAcpAgent) -> Unit = {},
    ): ExternalAgentSession = ExternalAgentSession(
        chatId = "c1",
        spec = spec,
        where = ExternalWhere.Phone("app"),
        initial = initial,
        sessionId = null,
        launcher = ExternalLauncher { _, _, scope: CoroutineScope ->
            FakeAcpAgent(scope).also { a ->
                a.on["session/prompt"] = { p ->
                    turns.prompts += promptText(p)
                    update(text("ok"))
                    buildJsonObject { put("stopReason", turns.ends.receive()) }
                }
                a.on["session/cancel"] = { turns.ends.trySend("cancelled"); null }
                configure(a)
                agents += a
            }
        },
        store = store,
        files = null,
        parent = backgroundScope,
        onBusy = { busy += it },
        persistDelayMs = 10,
        initialQueue = initialQueue,
        undoNotes = notes,
    )

    private fun promptText(p: JsonObject): String = (p["prompt"] as JsonArray).joinToString("|") { b ->
        b.jsonObject["text"]?.jsonPrimitive?.content ?: b.jsonObject["type"]!!.jsonPrimitive.content
    }

    /** Runs what the sessions launched (their saves run in the background scope, which advanceUntilIdle skips). */
    private fun TestScope.settle() {
        testScheduler.advanceTimeBy(100)
        testScheduler.runCurrent()
    }

    private fun users(s: ExternalAgentSession) = s.state.value.transcript.items.filterIsInstance<ExternalItem.User>().map { it.text }

    private fun steeringAgent(outcome: suspend FakeAcpAgent.(JsonObject) -> JsonElement?): (FakeAcpAgent) -> Unit = { a ->
        a.on["initialize"] = {
            buildJsonObject {
                put("protocolVersion", 1)
                put("agentCapabilities", buildJsonObject { })
                put("_meta", buildJsonObject { put("steering", buildJsonObject { put("supported", true) }) })
            }
        }
        a.on["_session/steering"] = outcome
    }

    @Test
    fun `messages sent while the agent works queue, then go as one prompt at end_turn with a bubble each`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        val busy = mutableListOf<Boolean>()
        val s = session(agents, turns, busy = busy)
        val phases = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { s.state.collect { phases += it.phase::class.simpleName.orEmpty() } }
        s.send("Fix the build")
        s.state.first { it.working }
        s.send("also the tests")
        s.send("and update the docs")
        assertEquals(listOf("also the tests", "and update the docs"), s.state.value.queue.map { it.text })
        assertEquals(listOf("Fix the build"), users(s), "queued messages aren't in the transcript yet")
        phases.clear()
        turns.ends.send("end_turn")
        s.state.first { it.queue.isEmpty() && turns.prompts.size == 2 }
        assertEquals("also the tests\n\nand update the docs", turns.prompts[1])
        assertEquals(listOf("Fix the build", "also the tests", "and update the docs"), users(s))
        assertFalse("Ready" in phases, "the chat never looks idle between the turns, so no \"finished\": $phases")
        turns.ends.send("end_turn")
        s.state.first { it.phase == ExternalPhase.Ready }
        advanceUntilIdle()
        assertEquals(listOf(true, false), busy, "busy once for both turns")
    }

    @Test
    fun `after Stop, an error, a refusal or the agent ending the queue is held and never goes by itself`() = runTest {
        for (end in listOf("cancelled", "refusal", "max_tokens")) {
            val agents = mutableListOf<FakeAcpAgent>()
            val turns = Turns()
            val s = session(agents, turns)
            s.send("first")
            s.state.first { it.working }
            s.send("second")
            if (end == "cancelled") s.stop() else turns.ends.send(end)
            val held = s.state.first { it.phase == ExternalPhase.Ready }
            advanceUntilIdle()
            assertTrue(held.queueHeld, end)
            assertEquals(listOf("second"), s.state.value.queue.map { it.text }, end)
            assertEquals(1, turns.prompts.size, "$end: nothing more was sent")
            // The banner's Send sends it.
            s.resend()
            s.state.first { turns.prompts.size == 2 }
            assertEquals("second", turns.prompts[1])
            assertTrue(s.state.value.queue.isEmpty())
        }
    }

    @Test
    fun `an error holds the queue, Retry lets it go after the retried message`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        var fail = true
        val s = session(agents, turns, configure = { a ->
            val normal = a.on["session/prompt"]!!
            a.on["session/prompt"] = { p ->
                if (fail) {
                    fail = false
                    turns.ends.receive()
                    error(received.last { it["method"]?.jsonPrimitive?.content == "session/prompt" }["id"]!!, -32603, "Overloaded")
                    null
                } else {
                    normal(p)
                }
            }
        })
        s.send("first")
        s.state.first { it.working }
        s.send("second")
        turns.ends.send("go")
        val failed = s.state.first { it.failed != null }
        assertTrue(failed.queueHeld)
        s.retry()
        turns.ends.send("end_turn")
        s.state.first { turns.prompts.size == 2 }
        assertEquals(listOf("first", "second"), turns.prompts)
    }

    @Test
    fun `a sign-in in the middle of a turn keeps the queue, and after it the message goes again with the queue`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        var first = true
        val s = session(agents, turns, configure = { a ->
            val normal = a.on["session/prompt"]!!
            a.on["session/prompt"] = { p ->
                if (first) {
                    first = false
                    turns.ends.receive()
                    error(received.last { it["method"]?.jsonPrimitive?.content == "session/prompt" }["id"]!!, -32000, "Authentication required")
                    null
                } else {
                    normal(p)
                }
            }
        })
        s.send("first")
        s.state.first { it.working }
        s.send("second")
        turns.ends.send("go")
        s.state.first { it.phase is ExternalPhase.SignIn }
        assertEquals(listOf("second"), s.state.value.queue.map { it.text })
        s.reconnect()
        s.state.first { turns.prompts.isNotEmpty() }
        assertEquals("first\n\nsecond", turns.prompts.single())
        assertEquals(listOf("first", "second"), users(s))
    }

    @Test
    fun `a message queued while the first waits for the agent to start goes with it, in order`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        val opened = kotlinx.coroutines.CompletableDeferred<Unit>()
        val s = session(agents, turns, configure = { a ->
            a.on["session/new"] = { opened.await(); buildJsonObject { put("sessionId", "s1") } }
        })
        s.send("first")
        s.state.first { it.connecting }
        s.send("second")
        assertEquals(listOf("second"), s.state.value.queue.map { it.text })
        opened.complete(Unit)
        s.state.first { turns.prompts.size == 1 }
        assertEquals("first\n\nsecond", turns.prompts.single())
        assertEquals(listOf("first", "second"), users(s))
        assertTrue(s.state.value.queue.isEmpty())
    }

    @Test
    fun `editing a queued message changes it, editing one that already went sends the text as a new message`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        val s = session(agents, turns)
        s.send("first")
        s.state.first { it.working }
        s.send("secnd")
        val id = s.state.value.queue.single().id
        s.editQueued(id, "second")
        assertEquals(listOf("second"), s.state.value.queue.map { it.text })
        turns.ends.send("end_turn")
        s.state.first { turns.prompts.size == 2 }
        // It went: an edit now is a new message, queued behind the running turn.
        s.editQueued(id, "third")
        assertEquals(listOf("third"), s.state.value.queue.map { it.text })
        s.removeQueued(s.state.value.queue.single().id)
        assertTrue(s.state.value.queue.isEmpty())
        turns.ends.send("end_turn")
        s.state.first { it.phase == ExternalPhase.Ready }
        assertEquals(2, turns.prompts.size)
    }

    @Test
    fun `Send now steers into the running turn when the agent takes it, and that message doesn't go again`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        val s = session(agents, turns, configure = steeringAgent { buildJsonObject { put("outcome", "injected") } })
        s.send("first")
        s.state.first { it.working }
        assertEquals(ExternalSteering.STEERING, s.state.value.steering)
        s.send("use the staging bucket")
        s.send("later")
        s.sendNow(s.state.value.queue.first().id)
        s.state.first { it.queue.size == 1 }
        assertEquals(listOf("first", "use the staging bucket"), users(s))
        val steer = agents.single().sent("_session/steering").single().params()
        assertEquals("promptRequired", steer["_meta"]!!.jsonObject["steering"]!!.jsonObject["idleBehavior"]!!.jsonPrimitive.content)
        assertEquals("use the staging bucket", (steer["prompt"] as JsonArray)[0].jsonObject["text"]!!.jsonPrimitive.content)
        turns.ends.send("end_turn")
        s.state.first { turns.prompts.size == 2 }
        assertEquals("later", turns.prompts[1])
    }

    @Test
    fun `a steer the agent doesn't take stays queued, -32601 turns steering off`() = runTest {
        val outcomes = ArrayDeque(listOf("promptRequired", "failed", "nope"))
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        val s = session(agents, turns, configure = steeringAgent { _ ->
            when (val o = outcomes.removeFirst()) {
                "nope" -> {
                    error(received.last { it["method"]?.jsonPrimitive?.content == "_session/steering" }["id"]!!, -32601, "Method not found")
                    null
                }
                else -> buildJsonObject { put("outcome", o) }
            }
        })
        s.send("first")
        s.state.first { it.working }
        s.send("second")
        repeat(3) { n ->
            s.sendNow(s.state.value.queue.single().id)
            s.state.first { agents.single().sent("_session/steering").size == n + 1 && it.queue.single().steer == ExternalQueued.Steer.LOCAL }
        }
        assertEquals(ExternalSteering.NONE, s.state.value.steering)
        assertFalse(s.state.value.steers(s.state.value.queue.single()))
        assertEquals(listOf("first"), users(s))
        turns.ends.send("end_turn")
        s.state.first { turns.prompts.size == 2 }
        assertEquals("second", turns.prompts[1])
    }

    @Test
    fun `while a permission is pending Send now stops the turn and sends instead of steering`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        val s = session(agents, turns, configure = { a ->
            steeringAgent { buildJsonObject { put("outcome", "injected") } }(a)
            val normal = a.on["session/prompt"]!!
            var first = true
            a.on["session/prompt"] = { p ->
                if (first) {
                    first = false
                    turns.prompts += promptText(p)
                    val params = buildJsonObject {
                        put("sessionId", "s1")
                        put("toolCall", buildJsonObject { put("toolCallId", "t1"); put("title", "Deploy") })
                        put("options", buildJsonArray { add(buildJsonObject { put("optionId", "ok"); put("name", "Allow"); put("kind", "allow_once") }) })
                    }
                    call(100, "session/request_permission", params)
                    buildJsonObject { put("stopReason", turns.ends.receive()) }
                } else {
                    normal(p)
                }
            }
        })
        s.send("deploy")
        s.state.first { it.permissions.isNotEmpty() }
        s.send("actually, stop and run the tests")
        assertFalse(s.state.value.canSteer, "no steering into a pending permission")
        s.sendNow(s.state.value.queue.single().id)
        s.state.first { turns.prompts.size == 2 }
        assertEquals(1, agents.single().sent("session/cancel").size)
        assertTrue(agents.single().sent("_session/steering").isEmpty())
        assertEquals("actually, stop and run the tests", turns.prompts[1])
        assertEquals(ExternalItem.Notice.Kind.STOPPED, s.state.value.transcript.items.filterIsInstance<ExternalItem.Notice>().single().kind)
    }

    @Test
    fun `Kiro takes a steer with _session-steer and says when it read it, or that the turn ended first`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        var n = 0
        val s = session(agents, turns, spec = kiro, configure = { a ->
            a.on["_session/steer"] = { p -> buildJsonObject { put("queued", true); put("messageId", "user_${++n}"); assertEquals("s1", p["sessionId"]!!.jsonPrimitive.content) } }
        })
        s.send("first")
        s.state.first { it.working }
        assertEquals(ExternalSteering.KIRO, s.state.value.steering)
        s.send("read me")
        s.send("too late")
        s.sendNow(s.state.value.queue[0].id)
        s.state.first { it.queue[0].steer == ExternalQueued.Steer.STEERED }
        s.sendNow(s.state.value.queue[1].id)
        s.state.first { it.queue[1].steer == ExternalQueued.Steer.STEERED }
        assertEquals("read me", agents.single().sent("_session/steer")[0].params()["message"]!!.jsonPrimitive.content)
        val agent = agents.single()
        agent.update(kiroInfo("steering_injected") { put("messageId", "user_1") })
        s.state.first { it.queue.size == 1 }
        assertEquals(listOf("first", "read me"), users(s))
        agent.update(kiroInfo("steering_cleared") { put("messageIds", buildJsonArray { add("user_2") }) })
        s.state.first { it.queue.single().steer == ExternalQueued.Steer.LOCAL }
        turns.ends.send("end_turn")
        s.state.first { turns.prompts.size == 2 }
        assertEquals("too late", turns.prompts[1])
    }

    @Test
    fun `Stop and send doesn't stop the agent when the queued turn after it runs longer than Stop's grace`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        val s = session(agents, turns)
        s.send("first")
        s.state.first { it.working }
        s.send("second")
        s.sendNow(s.state.value.queue.single().id)
        s.state.first { turns.prompts.size == 2 }
        testScheduler.advanceTimeBy(30_000)
        testScheduler.runCurrent()
        assertTrue(s.state.value.working, "the queued turn still runs: ${s.state.value.phase}")
        turns.ends.send("end_turn")
        s.state.first { it.phase == ExternalPhase.Ready }
        assertFalse(s.state.value.transcript.items.any { it is ExternalItem.Notice && it.kind == ExternalItem.Notice.Kind.ENDED })
    }

    @Test
    fun `Stop holds the queue even when the agent ends the turn as end_turn`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        // The cancel crosses the turn's own end: the agent answers end_turn.
        val s = session(agents, turns, configure = { a -> a.on["session/cancel"] = { null } })
        s.send("first")
        s.state.first { it.working }
        s.send("second")
        s.stop()
        s.state.first { (it.phase as? ExternalPhase.Working)?.stopping == true }
        turns.ends.send("end_turn")
        s.state.first { it.phase == ExternalPhase.Ready }
        settle()
        assertEquals(1, turns.prompts.size)
        assertTrue(s.state.value.queueHeld)
        assertEquals(listOf("second"), s.state.value.queue.map { it.text })
    }

    @Test
    fun `a steer still unanswered when the turn is stopped is never sent as well, and joins the transcript once taken`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        val answers = Channel<String>(Channel.UNLIMITED)
        val s = session(agents, turns, configure = steeringAgent { buildJsonObject { put("outcome", answers.receive()) } })
        s.send("first")
        s.state.first { it.working }
        s.send("second")
        s.sendNow(s.state.value.queue.single().id)
        s.state.first { it.queue.single().steer == ExternalQueued.Steer.SENDING }
        s.stop()
        s.state.first { it.phase == ExternalPhase.Ready }
        assertEquals(ExternalQueued.Steer.SENDING, s.state.value.queue.single().steer, "still the agent's to answer")
        s.resend()
        s.send("third")
        s.state.first { turns.prompts.size == 2 }
        assertEquals("third", turns.prompts[1], "the unanswered one doesn't go with it")
        answers.send("injected")
        s.state.first { it.queue.isEmpty() }
        assertEquals(1, users(s).count { it == "second" })
        assertTrue(turns.prompts.none { "second" in it })
    }

    @Test
    fun `queued messages the agent died before answering are marked not sent`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        var n = 0
        val s = session(agents, turns, configure = { a ->
            val normal = a.on["session/prompt"]!!
            a.on["session/prompt"] = { p ->
                if (++n == 1) {
                    normal(p)
                } else {
                    exit(1, "crashed")
                    null
                }
            }
        })
        s.send("first")
        s.state.first { it.working }
        s.send("second")
        turns.ends.send("end_turn")
        s.state.first { it.phase is ExternalPhase.Offline && it.unsent != null }
        assertEquals("second", s.state.value.unsent!!.text)
        assertTrue(s.state.value.transcript.items.filterIsInstance<ExternalItem.User>().single { it.text == "second" }.notSent)
    }

    @Test
    fun `Kiro saying it read a steer before answering the steer still counts it as read`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        val s = session(agents, turns, spec = kiro, configure = { a ->
            a.on["_session/steer"] = { _ ->
                update(kiroInfo("steering_injected") { put("messageId", "user_1") })
                buildJsonObject { put("queued", true); put("messageId", "user_1") }
            }
        })
        s.send("first")
        s.state.first { it.working }
        s.send("read me")
        s.sendNow(s.state.value.queue.single().id)
        s.state.first { it.queue.isEmpty() }
        assertEquals(listOf("first", "read me"), users(s))
        turns.ends.send("end_turn")
        s.state.first { it.phase == ExternalPhase.Ready }
        assertEquals(1, turns.prompts.size)
    }

    private fun kiroInfo(kind: String, extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("sessionUpdate", "session_info_update")
        put("_meta", buildJsonObject { put("kiro", buildJsonObject { put("kind", kind); extra() }) })
    }

    @Test
    fun `the queue is saved, after a restart it shows held and never goes until the user sends it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        val store = Store()
        val s = session(agents, turns, store = store)
        s.send("first")
        s.state.first { it.working }
        s.send("second")
        settle()
        assertEquals(listOf("second"), store.queues.last().map { it.text })

        val restored = store.queues.last()
        val again = session(mutableListOf(), Turns().also { it.ends.trySend("end_turn") }, initialQueue = restored)
        assertTrue(again.state.value.queueHeld)
        again.connect()
        again.state.first { it.phase == ExternalPhase.Ready }
        settle()
        assertTrue(again.state.value.queue.isNotEmpty(), "not sent by itself")
        again.resend()
        again.state.first { it.queue.isEmpty() && it.transcript.items.any { i -> i is ExternalItem.User } }
        assertEquals(listOf("second"), users(again))
    }

    @Test
    fun `discarding the held queue drops it and saves that`() = runTest {
        val store = Store()
        val s = session(mutableListOf(), Turns(), store = store, initialQueue = listOf(ExternalQueued("q1", "old", 0)))
        s.discardQueue()
        settle()
        assertTrue(s.state.value.queue.isEmpty())
        assertFalse(s.state.value.queueHeld)
        assertEquals(emptyList(), store.queues.last())
    }

    @Test
    fun `initialize's steering flag and Kiro's steering notes are read`() {
        val info = AcpAgentInfo.parse(buildJsonObject { put("protocolVersion", 1); put("_meta", buildJsonObject { put("steering", buildJsonObject { put("supported", true) }) }) })
        assertTrue(info.steering)
        assertEquals(ExternalSteering.STEERING, ExternalSteering.of(info, "codex"))
        assertEquals(ExternalSteering.KIRO, ExternalSteering.of(AcpAgentInfo.parse(buildJsonObject { put("protocolVersion", 1) }), "kiro"))
        assertEquals(ExternalSteering.NONE, ExternalSteering.of(AcpAgentInfo.parse(buildJsonObject { put("protocolVersion", 1) }), "gemini"))
        assertEquals(AcpUpdate.Steering(injected = "user_3"), AcpUpdate.parse(kiroInfo("steering_injected") { put("messageId", "user_3"); put("content", JsonPrimitive("x")) }))
        assertEquals(AcpUpdate.Steering(cleared = listOf("a", "b")), AcpUpdate.parse(kiroInfo("steering_cleared") { put("messageIds", buildJsonArray { add("a"); add("b") }) }))
    }

    @Test
    fun `what was undone goes with a steered message the agent takes, and waits when it doesn't`() = runTest {
        val outcomes = ArrayDeque(listOf("failed", "injected"))
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        val s = session(agents, turns, configure = steeringAgent { buildJsonObject { put("outcome", outcomes.removeFirst()) } })
        s.send("first")
        s.state.first { it.working && turns.prompts.size == 1 }
        notes.add("c1", dev.locus.core.data.agent.UndoNote(listOf("a.md")))
        s.send("second")
        s.sendNow(s.state.value.queue.single().id)
        settle()
        assertEquals(ExternalQueued.Steer.LOCAL, s.state.value.queue.single().steer)
        s.sendNow(s.state.value.queue.single().id)
        s.state.first { it.queue.isEmpty() }
        val steers = agents.single().sent("_session/steering").map { (it.params()["prompt"] as JsonArray)[0].jsonObject["text"]!!.jsonPrimitive.content }
        assertEquals(2, steers.size)
        steers.forEach { assertTrue(it.startsWith("[Locus: the user undid your changes to a.md.") && it.endsWith("\n\nsecond"), it) }
        assertEquals(null, notes.take("c1"))
        turns.ends.send("end_turn")
    }

    @Test
    fun `what was undone goes again with a steer Kiro cleared unread`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turns = Turns()
        val s = session(agents, turns, spec = kiro, configure = { a ->
            a.on["_session/steer"] = { buildJsonObject { put("queued", true); put("messageId", "user_1") } }
        })
        s.send("first")
        s.state.first { it.working && turns.prompts.size == 1 }
        notes.add("c1", dev.locus.core.data.agent.UndoNote(listOf("a.md")))
        s.send("too late")
        s.sendNow(s.state.value.queue.single().id)
        s.state.first { it.queue.single().steer == ExternalQueued.Steer.STEERED }
        agents.single().update(kiroInfo("steering_cleared") { put("messageIds", buildJsonArray { add("user_1") }) })
        s.state.first { it.queue.single().steer == ExternalQueued.Steer.LOCAL }
        turns.ends.send("end_turn")
        s.state.first { turns.prompts.size == 2 }
        assertTrue(turns.prompts[1].startsWith("[Locus: the user undid your changes to a.md.") && turns.prompts[1].endsWith("too late"), turns.prompts[1])
        turns.ends.send("end_turn")
    }

    @Test
    fun `what was undone goes with the next message when a steer Kiro cleared is dropped`() = runTest {
        val drops = listOf<ExternalAgentSession.() -> Unit>({ removeQueued(state.value.queue.single().id) }, { discardQueue() }, { editQueued(state.value.queue.single().id, "") })
        for (drop in drops) {
            val agents = mutableListOf<FakeAcpAgent>()
            val turns = Turns()
            val s = session(agents, turns, spec = kiro, configure = { a ->
                a.on["_session/steer"] = { buildJsonObject { put("queued", true); put("messageId", "user_1") } }
            })
            s.send("first")
            s.state.first { it.working && turns.prompts.size == 1 }
            notes.add("c1", dev.locus.core.data.agent.UndoNote(listOf("a.md")))
            s.send("too late")
            s.sendNow(s.state.value.queue.single().id)
            s.state.first { it.queue.single().steer == ExternalQueued.Steer.STEERED }
            agents.single().update(kiroInfo("steering_cleared") { put("messageIds", buildJsonArray { add("user_1") }) })
            s.state.first { it.queue.single().steer == ExternalQueued.Steer.LOCAL }
            s.drop()
            assertTrue(s.state.value.queue.isEmpty())
            s.send("next")
            turns.ends.send("end_turn")
            s.state.first { turns.prompts.size == 2 }
            assertEquals("[Locus: the user undid your changes to a.md. Read those files again before you change them.]\n\nnext", turns.prompts[1])
            turns.ends.send("end_turn")
            s.state.first { !it.working }
        }
    }
}
