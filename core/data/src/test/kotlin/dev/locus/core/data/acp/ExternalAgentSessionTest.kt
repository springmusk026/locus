package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import dev.locus.core.data.acp.FakeAcpAgent.Companion.text
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One external-agent chat against a scripted agent: streaming, permissions, Stop, sign-in, resume, a killed agent. */
class ExternalAgentSessionTest {
    private class Store : ExternalChatStore {
        var transcript: ExternalTranscript? = null
        var session: String? = null
        override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) {
            this.transcript = transcript
        }
        override suspend fun saveSession(chatId: String, sessionId: String?) {
            session = sessionId
        }
    }

    private val spec = AgentCatalog.builtIn.first { it.id == "gemini" }

    private fun TestScope.session(
        agents: MutableList<FakeAcpAgent>,
        store: Store = Store(),
        previous: String? = null,
        initial: ExternalTranscript = ExternalTranscript(),
        configure: (FakeAcpAgent) -> Unit = {},
        busy: MutableList<Boolean> = mutableListOf(),
    ): ExternalAgentSession = ExternalAgentSession(
        chatId = "c1",
        spec = spec,
        where = ExternalWhere.Phone("projects/app"),
        initial = initial,
        sessionId = previous,
        launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope).also { configure(it); agents += it } },
        store = store,
        files = null,
        parent = backgroundScope,
        onBusy = { busy += it },
        persistDelayMs = 10,
    )

    @Test
    fun `a message starts the agent, streams the reply into one bubble and saves the transcript`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val store = Store()
        val busy = mutableListOf<Boolean>()
        val s = session(agents, store, busy = busy, configure = { a ->
            a.on["session/prompt"] = {
                update(buildJsonObject { put("sessionUpdate", "agent_thought_chunk"); put("content", buildJsonObject { put("type", "text"); put("text", "Let me look") }) })
                update(buildJsonObject { put("sessionUpdate", "tool_call"); put("toolCallId", "t1"); put("title", "Read app.kt"); put("kind", "read"); put("status", "in_progress") })
                update(buildJsonObject { put("sessionUpdate", "tool_call_update"); put("toolCallId", "t1"); put("status", "completed") })
                update(buildJsonObject {
                    put("sessionUpdate", "plan")
                    put("entries", buildJsonArray { add(buildJsonObject { put("content", "Fix it"); put("priority", "high"); put("status", "in_progress") }) })
                })
                update(text("Done"))
                update(text("."))
                buildJsonObject { put("stopReason", "end_turn") }
            }
        })
        s.send("Fix the bug")
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.size >= 4 }
        advanceUntilIdle()
        val items = s.state.value.transcript.items
        assertEquals(listOf("u0", "t1", "c2", "a3"), items.map { it.key })
        assertEquals("Fix the bug", (items[0] as ExternalItem.User).text)
        assertEquals(AcpToolStatus.COMPLETED, (items[2] as ExternalItem.Tool).call.status)
        assertEquals(AcpToolKind.READ, (items[2] as ExternalItem.Tool).call.kind)
        assertEquals("Done.", (items[3] as ExternalItem.Agent).text)
        assertEquals(listOf(AcpPlanEntry("Fix it", "in_progress")), s.state.value.transcript.plan)
        assertEquals("/workspace/projects/app", agents.single().sent("session/new").single().params()["cwd"].let { (it as JsonPrimitive).content })
        assertEquals("s1", store.session)
        assertEquals(items, store.transcript?.items)
        assertEquals(listOf(true, false), busy)
    }

    @Test
    fun `a permission request shows the agent's options and sends the one picked`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val reply = CompletableDeferred<kotlinx.serialization.json.JsonObject>()
        val s = session(agents, configure = { a ->
            a.on["session/prompt"] = {
                val params = buildJsonObject {
                    put("sessionId", "s1")
                    put("toolCall", buildJsonObject { put("toolCallId", "t9"); put("title", "rm -rf build"); put("kind", "execute") })
                    put(
                        "options",
                        buildJsonArray {
                            add(buildJsonObject { put("optionId", "once"); put("name", "Allow once"); put("kind", "allow_once") })
                            add(buildJsonObject { put("optionId", "always"); put("name", "Always allow"); put("kind", "allow_always") })
                            add(buildJsonObject { put("optionId", "no"); put("name", "Reject"); put("kind", "reject_once") })
                        },
                    )
                }
                reply.complete(call(100, "session/request_permission", params))
                buildJsonObject { put("stopReason", "end_turn") }
            }
        })
        s.send("Clean up")
        val waiting = s.state.first { it.permissions.isNotEmpty() }.permissions.single()
        assertEquals(listOf("once", "always", "no"), waiting.options.map { it.id })
        assertEquals(AcpOptionKind.ALLOW_ALWAYS, waiting.options[1].kind)
        assertEquals("rm -rf build", waiting.call.title)
        s.answer(waiting.id, "always")
        val outcome = (reply.await()["result"] as kotlinx.serialization.json.JsonObject)["outcome"] as kotlinx.serialization.json.JsonObject
        assertEquals("always", (outcome["optionId"] as JsonPrimitive).content)
        s.state.first { it.phase == ExternalPhase.Ready }
        assertTrue(s.state.value.permissions.isEmpty())
    }

    @Test
    fun `Stop sends session-cancel, cancels a waiting permission and notes the stop`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val reply = CompletableDeferred<kotlinx.serialization.json.JsonObject>()
        val cancelled = CompletableDeferred<Unit>()
        val s = session(agents, configure = { a ->
            a.on["session/cancel"] = { cancelled.complete(Unit); null }
            a.on["session/prompt"] = {
                val params = buildJsonObject {
                    put("sessionId", "s1")
                    put("toolCall", buildJsonObject { put("toolCallId", "t1"); put("title", "Deploy") })
                    put("options", buildJsonArray { add(buildJsonObject { put("optionId", "ok"); put("name", "Allow"); put("kind", "allow_once") }) })
                }
                reply.complete(call(100, "session/request_permission", params))
                cancelled.await()
                buildJsonObject { put("stopReason", "cancelled") }
            }
        })
        s.send("Deploy")
        s.state.first { it.permissions.isNotEmpty() }
        s.stop()
        val outcome = (reply.await()["result"] as kotlinx.serialization.json.JsonObject)["outcome"] as kotlinx.serialization.json.JsonObject
        assertEquals("cancelled", (outcome["outcome"] as JsonPrimitive).content)
        val done = s.state.first { it.phase == ExternalPhase.Ready }
        val notice = done.transcript.items.last() as ExternalItem.Notice
        assertEquals(ExternalItem.Notice.Kind.STOPPED, notice.kind)
        assertEquals(1, agents.single().sent("session/cancel").size)
        // The tool call the stop interrupted doesn't spin on.
        assertTrue(done.transcript.items.filterIsInstance<ExternalItem.Tool>().all { it.call.status == AcpToolStatus.FAILED })
    }

    @Test
    fun `an agent that ignores Stop is stopped after the grace period`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { a ->
            a.on["session/prompt"] = {
                CompletableDeferred<Unit>().await()
                null
            }
        })
        s.send("Loop forever")
        s.state.first { it.working }
        s.stop()
        s.state.first { it.phase is ExternalPhase.Offline && it.transcript.items.lastOrNull() is ExternalItem.Notice }
        assertTrue(agents.single().closed)
        assertEquals(ExternalItem.Notice.Kind.STOPPED, (s.state.value.transcript.items.last() as ExternalItem.Notice).kind)
    }

    @Test
    fun `an agent that wants a sign-in offers its terminal method as a command`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { a ->
            a.authMethods = buildJsonArray {
                add(buildJsonObject { put("id", "login"); put("name", "Log in"); put("type", "terminal"); put("args", buildJsonArray { add("--login") }) })
                add(buildJsonObject { put("id", "oauth"); put("name", "Google") })
            }
            a.on["session/new"] = { _ ->
                error(received.last()["id"]!!, -32000, "Authentication required")
                null
            }
        })
        s.connect()
        val phase = s.state.first { it.phase is ExternalPhase.SignIn }.phase as ExternalPhase.SignIn
        assertEquals("gemini --acp '--login'", phase.terminal)
        assertEquals(listOf("login", "oauth"), phase.methods.map { it.id })
    }

    @Test
    fun `an agent killed by proot's filter says so and points at SSH`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { a ->
            a.on["session/prompt"] = {
                exit(159, "Bad system call")
                null
            }
        })
        s.send("Hi")
        val offline = s.state.first { it.phase is ExternalPhase.Offline && (it.phase as ExternalPhase.Offline).problem != null }
        assertIs<ExternalProblem.BadSystemCall>((offline.phase as ExternalPhase.Offline).problem)
        assertEquals(ExternalItem.Notice.Kind.ENDED, (offline.transcript.items.last() as ExternalItem.Notice).kind)
    }

    @Test
    fun `a program that isn't installed is reported as such`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { a ->
            a.on["initialize"] = { _ ->
                exit(127, "sh: gemini: not found")
                null
            }
        })
        s.connect()
        val offline = s.state.first { (it.phase as? ExternalPhase.Offline)?.problem != null }
        assertIs<ExternalProblem.NotInstalled>((offline.phase as ExternalPhase.Offline).problem)
    }

    @Test
    fun `Reconnect resumes with session-load without showing the replay twice`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val before = ExternalTranscript().user("Hi", 1).add({ ExternalItem.Agent(it, "Hello") }, "a")
        val store = Store()
        val s = session(agents, store, previous = "old", initial = before, configure = { a ->
            a.loadSession = true
            a.on["session/load"] = {
                update(buildJsonObject { put("sessionUpdate", "user_message_chunk"); put("content", buildJsonObject { put("type", "text"); put("text", "Hi") }) })
                update(text("Hello"))
                buildJsonObject { }
            }
        })
        s.connect()
        val ready = s.state.first { it.phase == ExternalPhase.Ready }
        assertEquals(before.items, ready.transcript.items.dropLast(1))
        assertEquals(ExternalItem.Notice.Kind.RESUMED, (ready.transcript.items.last() as ExternalItem.Notice).kind)
        assertEquals("old", (agents.single().sent("session/load").single().params()["sessionId"] as JsonPrimitive).content)
        assertEquals("old", store.session)
    }

    @Test
    fun `without session-load a reconnect starts a new session and says so`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, previous = "old", initial = ExternalTranscript().user("Hi", 1))
        s.connect()
        val ready = s.state.first { it.phase == ExternalPhase.Ready }
        assertEquals(ExternalItem.Notice.Kind.NEW_SESSION, (ready.transcript.items.last() as ExternalItem.Notice).kind)
        assertTrue(agents.single().sent("session/load").isEmpty())
    }

    @Test
    fun `close stops the program and leaves the chat offline without a problem`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents)
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        s.close()
        assertTrue(agents.single().closed)
        assertNull((s.state.value.phase as ExternalPhase.Offline).problem)
    }
}
