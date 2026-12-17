package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import dev.locus.core.data.acp.FakeAcpAgent.Companion.str
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The ACP follow-ups of 2026-12-17: `auth/status` before session/new, `auth/status_update` while the chat is open,
 * `session/close` when the chat is left, `session/delete` from the earlier sessions, and Kiro V3's credits per turn.
 * Each against an agent that offers it and one that doesn't (never called, or -32601 handled).
 */
class AcpFollowUpsTest {
    private class Store : ExternalChatStore {
        override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) = Unit
        override suspend fun saveSession(chatId: String, sessionId: String?) = Unit
    }

    private val ssh = ExternalWhere.Ssh("h1", "mac", "/Users/me/app")

    /** initialize as an agent advertising [sessionCaps] and, with [authStatus], auth.status. */
    private fun FakeAcpAgent.advertise(sessionCaps: List<String> = emptyList(), authStatus: Boolean = false) {
        on["initialize"] = {
            buildJsonObject {
                put("protocolVersion", 1)
                put(
                    "agentCapabilities",
                    buildJsonObject {
                        put("loadSession", true)
                        put("sessionCapabilities", buildJsonObject { sessionCaps.forEach { put(it, JsonObject(emptyMap())) } })
                        if (authStatus) put("auth", buildJsonObject { put("status", JsonObject(emptyMap())) })
                    },
                )
                put("authMethods", kotlinx.serialization.json.JsonArray(emptyList()))
            }
        }
    }

    private fun FakeAcpAgent.authAnswers(state: String) {
        on["auth/status"] = { buildJsonObject { put("state", state) } }
    }

    private fun TestScope.session(
        agents: MutableList<FakeAcpAgent>,
        where: ExternalWhere = ssh,
        signedIn: suspend () -> Boolean? = { null },
        previous: String? = null,
        onQuota: (QuotaSignal) -> Unit = {},
        configure: (FakeAcpAgent) -> Unit = {},
    ) = ExternalAgentSession(
        chatId = "c1",
        spec = AgentCatalog.builtIn.first { it.id == "claude-acp" },
        where = where,
        initial = ExternalTranscript(),
        sessionId = previous,
        launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope).also { configure(it); agents += it } },
        store = Store(),
        files = null,
        parent = backgroundScope,
        persistDelayMs = 10,
        signedIn = signedIn,
        onQuota = onQuota,
    )

    private fun notification(method: String, params: String): JsonObject =
        Json.parseToJsonElement("""{"jsonrpc":"2.0","method":"$method","params":$params}""").jsonObject

    // auth/status

    @Test
    fun `an agent that says it isn't signed in goes straight to the sign-in, without session-new`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { it.advertise(authStatus = true); it.authAnswers("unauthenticated") })
        s.connect()
        val phase = assertIs<ExternalPhase.SignIn>(s.state.first { it.phase is ExternalPhase.SignIn }.phase)
        assertEquals(ExternalPhase.SignIn.Why.AGENT_SAID, phase.why)
        assertEquals(1, agents.single().sent("auth/status").size)
        assertTrue(agents.single().sent("session/new").isEmpty())
        // Over SSH the agent keeps running: its own sign-in methods go through it.
        assertTrue(!agents.single().closed)
    }

    @Test
    fun `signed in, not required, unknown or an unknown state all go on to session-new`() = runTest {
        for (state in listOf("authenticated", "not_required", "unknown", "_vendor_state")) {
            val agents = mutableListOf<FakeAcpAgent>()
            val s = session(agents, configure = { it.advertise(authStatus = true); it.authAnswers(state) })
            s.connect()
            s.state.first { it.phase == ExternalPhase.Ready }
            assertEquals(1, agents.single().sent("session/new").size, state)
            s.dispose()
        }
    }

    @Test
    fun `an agent that doesn't advertise auth-status is never asked`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { it.advertise() })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        assertTrue(agents.single().sent("auth/status").isEmpty())
    }

    @Test
    fun `an agent that advertises auth-status but answers -32601 still opens its session`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        // No handler: FakeAcpAgent answers -32601.
        val s = session(agents, configure = { it.advertise(authStatus = true) })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        assertEquals(1, agents.single().sent("auth/status").size)
        assertEquals(1, agents.single().sent("session/new").size)
    }

    @Test
    fun `on the phone Locus's check comes first, and the agent is asked only when it can't tell`() = runTest {
        val found = mutableListOf<FakeAcpAgent>()
        session(found, where = ExternalWhere.Phone("app"), signedIn = { true }, configure = { it.advertise(authStatus = true); it.authAnswers("unauthenticated") }).also { s ->
            s.connect()
            s.state.first { it.phase == ExternalPhase.Ready }
            assertTrue(found.single().sent("auth/status").isEmpty())
        }
        val missing = mutableListOf<FakeAcpAgent>()
        session(missing, where = ExternalWhere.Phone("app"), signedIn = { false }, configure = { it.advertise(authStatus = true); it.authAnswers("authenticated") }).also { s ->
            s.connect()
            assertEquals(ExternalPhase.SignIn.Why.NO_CREDENTIAL, assertIs<ExternalPhase.SignIn>(s.state.first { it.phase is ExternalPhase.SignIn }.phase).why)
            assertTrue(missing.single().sent("auth/status").isEmpty())
        }
        val unsure = mutableListOf<FakeAcpAgent>()
        session(unsure, where = ExternalWhere.Phone("app"), signedIn = { null }, configure = { it.advertise(authStatus = true); it.authAnswers("unauthenticated") }).also { s ->
            s.connect()
            assertEquals(ExternalPhase.SignIn.Why.AGENT_SAID, assertIs<ExternalPhase.SignIn>(s.state.first { it.phase is ExternalPhase.SignIn }.phase).why)
            // On the phone the agent is stopped for the sign-in, as when Locus's check finds none.
            assertTrue(unsure.single().closed)
        }
    }

    @Test
    fun `a sign-out reported while the chat is idle shows the sign-in, while signed-in updates change nothing`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { it.advertise(authStatus = true); it.authAnswers("authenticated") })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        val agent = agents.single()
        agent.send(notification("auth/status_update", """{"state":"authenticated"}"""))
        // Claude's own duplicate of it is not the spec's notification and is ignored.
        agent.send(notification("_auth/status_update", """{"authStatus":{"kind":"none","label":"Not signed in"}}"""))
        agent.send(notification("auth/status_update", """{"state":"unauthenticated"}"""))
        val phase = assertIs<ExternalPhase.SignIn>(s.state.first { it.phase is ExternalPhase.SignIn }.phase)
        assertEquals(ExternalPhase.SignIn.Why.AGENT_SAID, phase.why)
    }

    @Test
    fun `auth-status_update from an agent that didn't advertise auth-status is ignored`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { it.advertise() })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        agents.single().send(notification("auth/status_update", """{"state":"unauthenticated"}"""))
        // A later message still goes: the chat stayed open.
        agents.single().on["session/prompt"] = { buildJsonObject { put("stopReason", "end_turn") } }
        s.send("hi")
        s.state.first { agents.single().sent("session/prompt").isNotEmpty() && it.phase == ExternalPhase.Ready }
        assertEquals(ExternalPhase.Ready, s.state.value.phase)
    }

    // session/close

    @Test
    fun `leaving the chat closes the session first where the agent offers it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { it.advertise(listOf("close")); it.on["session/close"] = { JsonObject(emptyMap()) } })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        s.close()
        val agent = agents.single()
        assertEquals("s1", agent.sent("session/close").single().params().str("sessionId"))
        assertTrue(agent.closed)
    }

    @Test
    fun `a chat deleted during a turn isn't closed with session-close, which would end the turn as a Stop`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val turn = CompletableDeferred<Unit>()
        val s = session(agents, configure = { a ->
            a.advertise(listOf("close"))
            a.on["session/close"] = { JsonObject(emptyMap()) }
            a.on["session/prompt"] = { _ ->
                turn.await()
                null
            }
        })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        s.send("Refactor it")
        s.state.first { it.phase is ExternalPhase.Working }
        s.close()
        assertTrue(agents.single().sent("session/close").isEmpty())
        assertTrue(agents.single().closed)
    }

    @Test
    fun `an agent without session-close is just stopped`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { it.advertise() })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        s.close()
        assertTrue(agents.single().sent("session/close").isEmpty())
        assertTrue(agents.single().closed)
    }

    @Test
    fun `a close refused, unknown to the agent or never answered still stops the agent`() = runTest {
        val answers: List<suspend FakeAcpAgent.(JsonObject) -> JsonElement?> = listOf(
            { p -> error(received.last { it.str("method") == "session/close" }["id"]!!, -32002, "Session not found: ${p.str("sessionId")}"); null },
            { _ -> error(received.last { it.str("method") == "session/close" }["id"]!!, -32601, "Method not found"); null },
            { _ ->
                CompletableDeferred<Unit>().await()
                null
            },
        )
        for (answer in answers) {
            val agents = mutableListOf<FakeAcpAgent>()
            val s = session(agents, configure = { it.advertise(listOf("close")); it.on["session/close"] = answer })
            s.connect()
            s.state.first { it.phase == ExternalPhase.Ready }
            s.close()
            assertTrue(agents.single().closed)
            assertIs<ExternalPhase.Offline>(s.state.value.phase)
        }
    }

    // session/delete

    @Test
    fun `deleting an earlier session sends session-delete, and one already gone counts as deleted`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { a ->
            a.advertise(listOf("delete", "list"))
            a.on["session/delete"] = { p ->
                if (p.str("sessionId") == "gone") {
                    error(received.last { it.str("method") == "session/delete" }["id"]!!, -32002, "Session not found")
                    null
                } else {
                    JsonObject(emptyMap())
                }
            }
        })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        s.deleteSession("old")
        s.deleteSession("gone")
        assertEquals(listOf("old", "gone"), agents.single().sent("session/delete").map { it.params().str("sessionId") })
    }

    @Test
    fun `an agent without session-delete is never asked, and the chat's own session can't be deleted`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { it.advertise(listOf("list")) })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        val e = assertFailsWith<AcpException> { s.deleteSession("old") }
        assertEquals(AcpException.METHOD_NOT_FOUND, e.code)
        assertTrue(agents.single().sent("session/delete").isEmpty())
        assertFailsWith<IllegalArgumentException> { s.deleteSession("s1") }
    }

    @Test
    fun `an agent's refusal to delete reaches the caller`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { a ->
            a.advertise(listOf("delete"))
            a.on["session/delete"] = { _ ->
                error(received.last { it.str("method") == "session/delete" }["id"]!!, -32603, "Session is in use")
                null
            }
        })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        assertEquals("Session is in use", assertFailsWith<AcpException> { s.deleteSession("old") }.message)
    }

    // Kiro V3 credits

    @Test
    fun `Kiro V3's turn_completion credits are passed on, live only, and its other info updates aren't`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val signals = java.util.Collections.synchronizedList(mutableListOf<QuotaSignal>())
        val s = session(agents, previous = "old", onQuota = { signals += it }, configure = { a ->
            a.advertise()
            // Replayed by session/load: an old turn's cost says nothing about the plan now.
            a.on["session/load"] = {
                update(Json.parseToJsonElement(KIRO_TURN_COMPLETION.replace("0.0082", "0.5")).jsonObject, "old")
                JsonObject(emptyMap())
            }
        })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        val agent = agents.single()
        agent.update(Json.parseToJsonElement(KIRO_CONTEXT_USAGE).jsonObject, "old")
        agent.update(Json.parseToJsonElement(KIRO_TURN_COMPLETION).jsonObject, "old")
        agent.update(Json.parseToJsonElement(KIRO_FOCUS).jsonObject, "old")
        // Metering changes nothing shown, so there's no state to wait for: wait for the signal itself.
        kotlinx.coroutines.withTimeout(5_000) { while (signals.none { it == QuotaSignal.Credits(0.0082) }) kotlinx.coroutines.delay(10) }
        assertEquals(listOf<QuotaSignal>(QuotaSignal.Credits(0.0082)), signals.toList())
    }

    @Test
    fun `Kiro V3 session_info_update shapes parse as kiro-cli 3_11 sends them`() {
        val turn = AcpUpdate.parse(Json.parseToJsonElement(KIRO_TURN_COMPLETION).jsonObject)
        assertEquals(AcpUpdate.Metering(0.0082), turn)
        assertIs<AcpUpdate.Other>(AcpUpdate.parse(Json.parseToJsonElement(KIRO_CONTEXT_USAGE).jsonObject))
        // focus_update carries the session's title at the top level too: still a title.
        assertEquals(AcpUpdate.Title("Fix the login bug"), AcpUpdate.parse(Json.parseToJsonElement(KIRO_FOCUS).jsonObject))
        // A summary in another unit isn't credits; none at all is no metering.
        val other = """{"sessionUpdate":"session_info_update","_meta":{"kiro":{"kind":"turn_completion","promptTurnSummaries":[{"unit":"token","usage":120}]}}}"""
        assertIs<AcpUpdate.Other>(AcpUpdate.parse(Json.parseToJsonElement(other).jsonObject))
        assertNull(QuotaParsers.kiroTurnCredits(null))
    }

    // What Locus reads and sends at initialize

    @Test
    fun `capabilities are read from what each agent advertised on the phone`() {
        fun info(name: String) = AcpAgentInfo.parse(
            Json.parseToJsonElement(javaClass.getResourceAsStream("/acp/$name.json")!!.readBytes().decodeToString()).jsonObject["initialize"]!!,
        )
        val claude = info("claude")
        assertTrue(claude.closeSession && claude.deleteSession && claude.authStatus)
        val codex = info("codex")
        assertTrue(codex.closeSession && codex.deleteSession && codex.authStatus)
        val copilot = info("copilot")
        assertTrue(copilot.closeSession && !copilot.deleteSession && !copilot.authStatus)
        val agy = info("agy")
        assertTrue(agy.closeSession && !agy.deleteSession && !agy.authStatus)
        // Kiro 3.9.0 on the phone (its V2 engine) advertised none of them.
        val kiro = info("kiro")
        assertTrue(!kiro.closeSession && !kiro.deleteSession && !kiro.authStatus)
    }

    @Test
    fun `an auth state Locus doesn't know is unknown`() {
        assertEquals(AcpAuthStatus.State.UNKNOWN, AcpAuthStatus.parse(Json.parseToJsonElement("""{"state":"_kiro_pending"}""")).state)
        assertEquals(AcpAuthStatus.State.UNKNOWN, AcpAuthStatus.parse(Json.parseToJsonElement("""{}""")).state)
        assertEquals(AcpAuthStatus.State.UNAUTHENTICATED, AcpAuthStatus.parse(Json.parseToJsonElement("""{"state":"unauthenticated"}""")).state)
    }

    @Test
    fun `initialize opts in to Copilot's read-only shell commands under its own _meta key`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        val client = AcpClient(agent, backgroundScope, NoHost, files = false, terminalAuth = false)
        client.start()
        client.initialize()
        val caps = agent.sent("initialize").single().params()["clientCapabilities"]!!.jsonObject
        val copilot = caps["_meta"]!!.jsonObject["github.com/copilot"]!!.jsonObject
        assertEquals("true", copilot["approveReadOnlyShellCommands"].toString())
    }

    private object NoHost : AcpClientHost {
        override fun onUpdate(sessionId: String, update: AcpUpdate) = Unit
        override suspend fun requestPermission(request: AcpPermissionRequest): String? = null
        override suspend fun readTextFile(sessionId: String, path: String, line: Int?, limit: Int?) = ""
        override suspend fun writeTextFile(sessionId: String, path: String, content: String) = Unit
    }

    private companion object {
        // Shapes as kiro-cli 3.11.1 sent them over ACP (2026-12-17); ids and text made up.
        const val KIRO_TURN_COMPLETION = """{"sessionUpdate":"session_info_update","_meta":{"kiro":{"promptTurnSummaries":[{"unit":"credit","unitPlural":"credits","usage":0.0082,"usedTools":["read_file"]}],"elapsedTime":13122,"status":"success","kind":"turn_completion","executionId":"e1","turnId":"e1","requestIds":["r1"]}}}"""
        const val KIRO_CONTEXT_USAGE = """{"sessionUpdate":"session_info_update","_meta":{"kiro":{"contextUsage":{"usagePercentage":0.9,"summarizationThreshold":80},"kind":"context_usage","usagePercentage":0.9,"summarizationThreshold":80}}}"""
        const val KIRO_FOCUS = """{"sessionUpdate":"session_info_update","title":"Fix the login bug","_meta":{"kiro":{"focus":{"title":"Fix the login bug"},"kind":"focus_update","title":"Fix the login bug"}}}"""
    }
}
