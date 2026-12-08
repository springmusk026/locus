package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import dev.locus.core.data.acp.FakeAcpAgent.Companion.s
import dev.locus.core.data.acp.FakeAcpAgent.Companion.text
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A chat with what the agent advertises: options, earlier sessions, prompts with files, and terminals. */
class ExternalSessionFeaturesTest {
    private class Store : ExternalChatStore {
        var transcript: ExternalTranscript? = null
        override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) {
            this.transcript = transcript
        }
        override suspend fun saveSession(chatId: String, sessionId: String?) = Unit
    }

    private fun fixture(name: String): JsonObject =
        Json.parseToJsonElement(javaClass.getResourceAsStream("/acp/$name.json")!!.readBytes().decodeToString()).jsonObject

    /** An agent that answers initialize as [name] did on the phone, and session/new likewise. */
    private fun like(name: String, a: FakeAcpAgent) {
        val f = fixture(name)
        a.on["initialize"] = { f["initialize"]!! }
        a.on["session/new"] = { JsonObject(f["sessionNew"]!!.jsonObject + ("sessionId" to kotlinx.serialization.json.JsonPrimitive("s1"))) }
    }

    private fun TestScope.session(
        agents: MutableList<FakeAcpAgent>,
        previous: String? = null,
        initial: ExternalTranscript = ExternalTranscript(),
        store: Store = Store(),
        starter: TerminalStarter? = null,
        onQuota: (QuotaSignal) -> Unit = {},
        configure: (FakeAcpAgent) -> Unit = {},
    ) = ExternalAgentSession(
        chatId = "c1",
        spec = AgentCatalog.builtIn.first { it.id == "claude-acp" },
        where = ExternalWhere.Phone("projects/app"),
        initial = initial,
        sessionId = previous,
        launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope).also { configure(it); agents += it } },
        store = store,
        files = null,
        parent = backgroundScope,
        persistDelayMs = 10,
        terminalStarter = starter,
        onQuota = onQuota,
    )

    @Test
    fun `the plan window on a usage_update and Kiro's credits per turn are passed on`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val signals = java.util.Collections.synchronizedList(mutableListOf<QuotaSignal>())
        val s = session(agents, onQuota = { signals += it }, configure = { a -> like("claude", a) })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        val agent = agents.single()
        agent.send(Json.parseToJsonElement("""{"jsonrpc":"2.0","method":"_kiro.dev/metadata","params":{"sessionId":"s1","contextUsagePercentage":3.6,"meteringUsage":[{"unit":"credit","value":0.25}]}}""").jsonObject)
        agent.update(
            Json.parseToJsonElement(
                """{"sessionUpdate":"usage_update","used":1000,"size":200000,"_meta":{"_claude/rateLimit":{"status":"allowed","rateLimitType":"five_hour","utilization":0.4,"resetsAt":1796746433}}}""",
            ).jsonObject,
        )
        s.state.first { it.transcript.usage != null }
        assertEquals(listOf(QuotaSignal.Credits(0.25), QuotaSignal.Window(QuotaWindow(QuotaWindow.Kind.FIVE_HOUR, used = 0.4, resetsAt = 1_796_746_433_000L))), signals.toList())
        assertEquals(1000, s.state.value.transcript.usage?.used)
    }

    @Test
    fun `an option changes at once, then follows the agent's answer`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val answer = CompletableDeferred<Unit>()
        val s = session(agents, configure = { a ->
            like("claude", a)
            a.on["session/set_config_option"] = { p ->
                answer.await()
                run {
                    val options = fixture("claude")["sessionNew"]!!.jsonObject["configOptions"]!!.jsonArray.map { o ->
                        val id = (o.jsonObject["id"] as kotlinx.serialization.json.JsonPrimitive).content
                        // The agent also lowers the effort for the new model.
                        when (id) {
                            "model" -> JsonObject(o.jsonObject + ("currentValue" to p["value"]!!))
                            "effort" -> JsonObject(o.jsonObject + ("currentValue" to kotlinx.serialization.json.JsonPrimitive("low")))
                            else -> o
                        }
                    }
                    buildJsonObject { put("configOptions", kotlinx.serialization.json.JsonArray(options)) }
                }
            }
        })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        assertEquals("default", s.state.value.options.first { it.id == "model" }.current)
        s.setOption("model", "haiku")
        assertEquals("haiku", s.state.value.options.first { it.id == "model" }.current)
        answer.complete(Unit)
        s.state.first { st -> st.options.first { it.id == "effort" }.current == "low" }
        assertEquals("haiku", s.state.value.options.first { it.id == "model" }.current)
    }

    @Test
    fun `a refused option goes back to what it was`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { a ->
            like("claude", a)
            a.on["session/set_config_option"] = {
                error(received.last { m -> m["method"]?.toString() == "\"session/set_config_option\"" }["id"]!!, -32602, "nope")
                null
            }
        })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        s.setOption("fast", "true")
        assertEquals("true", s.state.value.options.first { it.id == "fast" }.current)
        // The agent's refusal puts it back (background work: waited for, not advanced to).
        s.state.first { st -> st.options.first { it.id == "fast" }.current == "false" }
        assertEquals(1, agents.single().sent("session/set_config_option").size)
    }

    @Test
    fun `a session picked from the agent's list is loaded and its replay becomes the transcript`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, previous = "old-1", configure = { a ->
            like("claude", a)
            a.on["session/load"] = {
                update(buildJsonObject { put("sessionUpdate", "user_message_chunk"); put("content", buildJsonObject { put("type", "text"); put("text", "Fix the ") }) }, "old-1")
                update(buildJsonObject { put("sessionUpdate", "user_message_chunk"); put("content", buildJsonObject { put("type", "text"); put("text", "login") }) }, "old-1")
                update(buildJsonObject { put("sessionUpdate", "tool_call"); put("toolCallId", "t1"); put("title", "Read login.kt"); put("kind", "read"); put("status", "completed") }, "old-1")
                update(text("Fixed."), "old-1")
                JsonObject(emptyMap())
            }
        })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        val items = s.state.value.transcript.items
        assertEquals("Fix the login", (items[0] as ExternalItem.User).text)
        assertEquals("Read login.kt", (items[1] as ExternalItem.Tool).call.title)
        assertEquals("Fixed.", (items[2] as ExternalItem.Agent).text)
        assertTrue(agents.single().sent("session/resume").isEmpty())
    }

    @Test
    fun `a chat Locus has a transcript of goes on with session-resume when the agent has it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val initial = ExternalTranscript().user("Hi", 0)
        val s = session(agents, previous = "s1", initial = initial, configure = { a ->
            like("claude", a)
            a.on["session/resume"] = { fixture("claude")["sessionNew"]!! }
        })
        s.connect()
        s.state.first { it.phase == ExternalPhase.Ready }
        assertTrue(agents.single().sent("session/load").isEmpty())
        assertEquals("/workspace/projects/app", agents.single().sent("session/resume").single().params().s("cwd"))
        assertEquals(ExternalItem.Notice.Kind.RESUMED, (s.state.value.transcript.items.last() as ExternalItem.Notice).kind)
        assertEquals(5, s.state.value.options.size)
    }

    @Test
    fun `earlier sessions are listed for the chat's folder, starting the agent first`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents, configure = { a ->
            like("claude", a)
            a.on["session/list"] = { buildJsonObject { put("sessions", buildJsonArray { add(buildJsonObject { put("sessionId", "x"); put("cwd", "/workspace/projects/app"); put("title", "Old") }) }) } }
        })
        val page = s.listSessions()
        assertEquals(listOf(AcpSessionInfo("x", "/workspace/projects/app", "Old", null)), page.sessions)
        assertEquals("/workspace/projects/app", agents.single().sent("session/list").single().params().s("cwd"))
    }

    @Test
    fun `files and pictures go after the text and show on the user's message`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val store = Store()
        val s = session(agents, store = store, configure = { like("claude", it) })
        val link = AcpPromptBlock.Link("file:///workspace/projects/app/a.kt", "a.kt")
        val picture = AcpPromptBlock.Image("AAAA", "image/png")
        val attachments = listOf(ExternalAttachment("a.kt", "/workspace/projects/app/a.kt", "text/plain", image = false), ExternalAttachment("shot.png", "/data/x/shot.png", "image/png", image = true))
        s.send("Why does @a.kt fail?", listOf(link, picture), attachments)
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.size >= 2 }
        val prompt = agents.single().sent("session/prompt").single().params()["prompt"]!!.jsonArray.map { it.jsonObject.s("type") }
        assertEquals(listOf("text", "resource_link", "image"), prompt)
        assertEquals(attachments, (s.state.value.transcript.items.first() as ExternalItem.User).attachments)
        s.close()
        assertEquals(attachments, (ExternalTranscript.decode(store.transcript!!.encode()).items.first() as ExternalItem.User).attachments)
    }

    @Test
    fun `a terminal's output shows live in its tool call, and how it ended is kept`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val out = Channel<String>(Channel.UNLIMITED)
        val exit = CompletableDeferred<Int>()
        val starter = TerminalStarter { _, _, _ ->
            object : TerminalProcess {
                override suspend fun pump(onText: (String) -> Unit) { for (t in out) onText(t) }
                override suspend fun awaitExit() = exit.await()
                override suspend fun kill() { out.close(); exit.complete(137) }
            }
        }
        val created = CompletableDeferred<String>()
        val finish = CompletableDeferred<Unit>()
        val store = Store()
        val s = session(agents, store = store, starter = starter, configure = { a ->
            like("claude", a)
            a.on["session/prompt"] = {
                val r = call(50, "terminal/create", buildJsonObject { put("sessionId", "s1"); put("command", "npm test") })
                val id = r["result"]!!.jsonObject.s("terminalId")
                update(buildJsonObject {
                    put("sessionUpdate", "tool_call"); put("toolCallId", "t1"); put("title", "npm test"); put("kind", "execute"); put("status", "in_progress")
                    put("content", buildJsonArray { add(buildJsonObject { put("type", "terminal"); put("terminalId", id) }) })
                })
                created.complete(id)
                finish.await()
                call(51, "terminal/wait_for_exit", buildJsonObject { put("sessionId", "s1"); put("terminalId", id) })
                call(52, "terminal/release", buildJsonObject { put("sessionId", "s1"); put("terminalId", id) })
                update(buildJsonObject { put("sessionUpdate", "tool_call_update"); put("toolCallId", "t1"); put("status", "completed") })
                buildJsonObject { put("stopReason", "end_turn") }
            }
        })
        assertTrue(agents.isEmpty())
        s.send("Run the tests")
        val id = created.await()
        out.send("2 passed\n")
        s.state.first { it.terminals[id]?.output == "2 passed\n" }
        out.close()
        exit.complete(0)
        finish.complete(Unit)
        s.state.first { st -> st.phase == ExternalPhase.Ready && st.transcript.items.any { it is ExternalItem.Tool && it.call.status == AcpToolStatus.COMPLETED } }
        s.close()
        val call = (s.state.value.transcript.items.first { it is ExternalItem.Tool } as ExternalItem.Tool).call
        assertEquals(AcpToolContent.Terminal(id, "2 passed\n", exitCode = 0), call.content.single())
        assertTrue(id !in s.state.value.terminals)
        // Reopened later, the chat still has it.
        assertEquals(call, (ExternalTranscript.decode(store.transcript!!.encode()).items.first { it is ExternalItem.Tool } as ExternalItem.Tool).call)
        val init = agents.single().sent("initialize").single().params()
        assertEquals("true", (init["clientCapabilities"]!!.jsonObject["terminal"] as kotlinx.serialization.json.JsonPrimitive).content)
    }
}
