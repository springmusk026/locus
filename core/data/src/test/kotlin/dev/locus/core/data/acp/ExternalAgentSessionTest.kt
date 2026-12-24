package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import dev.locus.core.data.acp.FakeAcpAgent.Companion.text
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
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

    private val spec = AgentCatalog.legacy.first { it.id == "gemini" }

    private fun TestScope.session(
        agents: MutableList<FakeAcpAgent>,
        store: ExternalChatStore = Store(),
        previous: String? = null,
        initial: ExternalTranscript = ExternalTranscript(),
        configure: (FakeAcpAgent) -> Unit = {},
        busy: MutableList<Boolean> = mutableListOf(),
        where: ExternalWhere = ExternalWhere.Phone("projects/app"),
        signedIn: suspend () -> Boolean? = { null },
        agent: ExternalAgentSpec = spec,
    ): ExternalAgentSession = ExternalAgentSession(
        chatId = "c1",
        spec = agent,
        where = where,
        initial = initial,
        sessionId = previous,
        launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope).also { configure(it); agents += it } },
        store = store,
        files = null,
        parent = backgroundScope,
        onBusy = { busy += it },
        persistDelayMs = 10,
        signedIn = signedIn,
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
    fun `two saves at once land in order, so the transcript stored is the latest`() = runTest {
        // The first save is slow (the database is busy); a second starts while it waits.
        val entered = CompletableDeferred<Unit>()
        val slow = CompletableDeferred<Unit>()
        val store = object : ExternalChatStore {
            val saved = mutableListOf<ExternalTranscript>()
            var calls = 0
            override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) {
                if (calls++ == 0) {
                    entered.complete(Unit)
                    slow.await()
                }
                saved += transcript
            }
            override suspend fun saveSession(chatId: String, sessionId: String?) = Unit
        }
        val s = session(mutableListOf(), store)
        s.noteTitle("First", fromAgent = false)
        entered.await()
        s.noteTitle("Second", fromAgent = false)
        val closing = launch { s.close() }
        runCurrent()
        slow.complete(Unit)
        closing.join()
        assertEquals(listOf("First", "Second"), store.saved.map { it.titles.auto })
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

    /** An agent that never answers session/new (Codex waiting for a sign-in it doesn't have). */
    private fun FakeAcpAgent.hangOnNewSession() {
        on["session/new"] = { _ ->
            stderr = "Reloading auth: remote control requires ChatGPT authentication"
            CompletableDeferred<Unit>().await()
            null
        }
    }

    @Test
    fun `an agent that never opens a session times out with its output instead of hanging`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { it.hangOnNewSession() }, signedIn = { true })
        s.send("hi")
        val offline = s.state.first { (it.phase as? ExternalPhase.Offline)?.problem != null }
        val problem = assertIs<ExternalProblem.Timeout>((offline.phase as ExternalPhase.Offline).problem)
        assertEquals("session/new", problem.method)
        assertTrue("remote control requires ChatGPT authentication" in problem.stderr)
        // The program is stopped and the message isn't left waiting.
        assertTrue(agents.single().closed)
        assertNull(offline.queued)
    }

    @Test
    fun `a session that times out while the agent isn't signed in asks for a sign-in and keeps the message`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        // Over SSH Locus doesn't check first: only after the agent stopped answering.
        val s = session(agents, configure = { it.hangOnNewSession() }, where = ExternalWhere.Ssh("h1", "mac", "/Users/me/app"), signedIn = { false })
        s.send("hi")
        val phase = s.state.first { it.phase is ExternalPhase.SignIn }
        assertEquals(ExternalPhase.SignIn.Why.TIMED_OUT, (phase.phase as ExternalPhase.SignIn).why)
        assertEquals("hi", phase.queued)
        assertTrue(agents.single().closed)
    }

    @Test
    fun `on the phone a missing sign-in is found before session-new is sent`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { it.hangOnNewSession() }, signedIn = { false })
        s.send("hi")
        val phase = s.state.first { it.phase is ExternalPhase.SignIn }.phase as ExternalPhase.SignIn
        assertEquals(ExternalPhase.SignIn.Why.NO_CREDENTIAL, phase.why)
        assertTrue(agents.single().sent("session/new").isEmpty())
    }

    @Test
    fun `after signing in the message waiting for it is sent by itself`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        var signed = false
        val s = session(agents, signedIn = { signed })
        s.send("hi")
        s.state.first { it.phase is ExternalPhase.SignIn }
        signed = true
        s.reconnect()
        val ready = s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        assertEquals("hi", (agents.last().sent("session/prompt").single().params()["prompt"] as kotlinx.serialization.json.JsonArray).let { (it[0] as kotlinx.serialization.json.JsonObject)["text"].let { t -> (t as JsonPrimitive).content } })
        // The user's message shows once.
        assertEquals(1, ready.transcript.items.count { it is ExternalItem.User })
    }

    @Test
    fun `auth required in the middle of a chat asks for a sign-in, then sends the message again`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        var first = true
        val s = session(agents, configure = { a ->
            a.on["session/prompt"] = { _ ->
                if (first) {
                    first = false
                    error(received.last()["id"]!!, -32000, "Authentication required")
                    null
                } else {
                    update(text("Hello"))
                    buildJsonObject { put("stopReason", "end_turn") }
                }
            }
        })
        s.send("hi")
        val signIn = s.state.first { it.phase is ExternalPhase.SignIn }
        assertEquals("hi", signIn.queued)
        s.reconnect()
        val done = s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        assertEquals(1, done.transcript.items.count { it is ExternalItem.User })
        assertEquals(2, agents.sumOf { it.sent("session/prompt").size })
    }

    @Test
    fun `Try anyway skips the sign-in check once`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, signedIn = { false })
        s.send("hi")
        s.state.first { it.phase is ExternalPhase.SignIn }
        s.reconnect(anyway = true)
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        assertEquals(1, agents.last().sent("session/new").size)
    }

    @Test
    fun `an initialize that never comes back is a timeout, not a hang`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { a ->
            a.on["initialize"] = { _ ->
                CompletableDeferred<Unit>().await()
                null
            }
        })
        s.connect()
        val offline = s.state.first { (it.phase as? ExternalPhase.Offline)?.problem != null }
        assertEquals("initialize", assertIs<ExternalProblem.Timeout>((offline.phase as ExternalPhase.Offline).problem).method)
    }

    @Test
    fun `a -32000 that isn't about signing in is the agent's error, with Retry, not a sign-in`() = runTest {
        // Kiro on the phone, signed in, its account suspended: Locus opened the sign-in sheet, whose login said "Already logged in".
        val message = "Your User ID is temporarily suspended. We detected unusual user activity and locked it as a security precaution. " +
            "To restore access, please contact our support team to verify your identity: https://support.aws.amazon.com/#/contacts/kiro (Request ID: 00000000-0000-4000-8000-000000000000)"
        val data = buildJsonObject { put("errorType", "TemporarilySuspendedError"); put("retryErrorType", "CLIENT_ERROR"); put("requestId", "00000000-0000-4000-8000-000000000000") }
        val agents = mutableListOf<FakeAcpAgent>()
        var fail = true
        val s = session(agents, signedIn = { true }, configure = { a ->
            a.on["session/prompt"] = { _ ->
                if (fail) {
                    error(received.last()["id"]!!, -32000, message, data)
                    null
                } else {
                    update(text("Hello"))
                    buildJsonObject { put("stopReason", "end_turn") }
                }
            }
        })
        s.send("hi")
        val failed = s.state.first { it.failed != null }
        assertEquals(ExternalPhase.Ready, failed.phase)
        assertEquals(message.substringBefore(" (Request ID"), failed.failed?.message)
        assertEquals("https://support.aws.amazon.com/#/contacts/kiro", failed.failed?.link)
        assertNull(failed.queued)
        assertEquals(false, failed.failed?.limit)
        fail = false
        s.retry()
        val done = s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        assertNull(done.failed)
        assertEquals(1, done.transcript.items.count { it is ExternalItem.User })
        assertEquals(2, agents.single().sent("session/prompt").size)
    }

    @Test
    fun `a used-up free quota is the agent's error, marked as a limit`() = runTest {
        // OpenCode v2.5.1 (packages/cli/src/acp/error.ts): the kind is in the data.
        val message = "Internal error: Free usage limit reached. Connect a provider or subscribe to OpenCode Go to keep going, or switch models."
        val s = session(mutableListOf(), signedIn = { true }, configure = { a ->
            a.on["session/prompt"] = { _ ->
                error(received.last()["id"]!!, -32603, message, buildJsonObject { put("service", "session"); put("errorName", "provider.free-limit") })
                null
            }
        })
        s.send("hi")
        assertEquals(ExternalFailure(message, "hi", listOf(), limit = true), s.state.first { it.failed != null }.failed)
    }

    @Test
    fun `a -32000 without words about signing in still asks for one when the check finds none`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        var checks = 0
        // The check can't tell before the session opens, then finds no sign-in when the agent says -32000.
        val s = session(agents, signedIn = { if (checks++ == 0) null else false }, configure = { a ->
            a.on["session/prompt"] = { _ ->
                error(received.last()["id"]!!, -32000, "Request failed")
                null
            }
        })
        s.send("hi")
        val signIn = s.state.first { it.phase is ExternalPhase.SignIn }
        assertEquals("hi", signIn.queued)
    }

    /** An agent that works without a sign-in, as OpenCode does on its free models. */
    private val optional = spec.copy(signInOptional = true)

    @Test
    fun `an agent that needs no sign-in opens its session when Locus finds none`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, signedIn = { false }, agent = optional)
        s.send("hi")
        val ready = s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        assertEquals(ExternalPhase.Ready, ready.phase)
        assertEquals(1, agents.single().sent("session/new").size)
    }

    @Test
    fun `a session-new timeout from an agent that needs no sign-in is its own failure, not a sign-in`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { it.hangOnNewSession() }, signedIn = { false }, agent = optional)
        s.send("hi")
        val offline = s.state.first { (it.phase as? ExternalPhase.Offline)?.problem != null || it.phase is ExternalPhase.SignIn }
        assertEquals("session/new", assertIs<ExternalProblem.Timeout>((offline.phase as ExternalPhase.Offline).problem).method)
    }

    @Test
    fun `no models for an agent that needs no sign-in, while not signed in, asks to sign in to a provider`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        // OpenCode v2.5.1 with its free models gone: CatalogNotReadyError as -32603.
        val s = session(agents, signedIn = { false }, agent = optional, configure = { a ->
            a.on["session/new"] = { _ ->
                error(received.last()["id"]!!, -32603, "No models are available")
                null
            }
        })
        s.send("hi")
        val signIn = s.state.first { it.phase is ExternalPhase.SignIn }
        assertEquals(ExternalPhase.SignIn.Why.NO_FREE_MODELS, (signIn.phase as ExternalPhase.SignIn).why)
        assertEquals("hi", signIn.queued)
    }

    @Test
    fun `another session-new error from an agent that needs no sign-in stays an error`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, signedIn = { false }, agent = optional, configure = { a ->
            a.on["session/new"] = { _ ->
                error(received.last()["id"]!!, -32603, "Something broke")
                null
            }
        })
        s.send("hi")
        val end = s.state.first { (it.phase as? ExternalPhase.Offline)?.problem != null || it.phase is ExternalPhase.SignIn }
        assertIs<ExternalPhase.Offline>(end.phase)
    }
}
