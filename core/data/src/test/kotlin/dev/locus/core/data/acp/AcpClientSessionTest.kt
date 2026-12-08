package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.o
import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import dev.locus.core.data.acp.FakeAcpAgent.Companion.s
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The session methods beyond prompting: options, earlier sessions, prompts with files and pictures, and terminals. */
class AcpClientSessionTest {
    private open class Host : AcpClientHost {
        override fun onUpdate(sessionId: String, update: AcpUpdate) = Unit
        override suspend fun requestPermission(request: AcpPermissionRequest): String? = null
        override suspend fun readTextFile(sessionId: String, path: String, line: Int?, limit: Int?) = ""
        override suspend fun writeTextFile(sessionId: String, path: String, content: String) = Unit
    }

    private fun fixture(name: String): JsonObject =
        Json.parseToJsonElement(javaClass.getResourceAsStream("/acp/$name.json")!!.readBytes().decodeToString()).jsonObject

    @Test
    fun `terminals and boolean options are advertised only when Locus offers them`() = runTest {
        for (terminals in listOf(true, false)) {
            val agent = FakeAcpAgent(backgroundScope)
            val client = AcpClient(agent, backgroundScope, Host(), files = true, terminalAuth = true, terminals = terminals)
            client.start()
            client.initialize()
            val caps = agent.sent("initialize").single().params().o("clientCapabilities")
            assertEquals(terminals.toString(), caps.s("terminal"))
            assertEquals(JsonObject(emptyMap()), caps.o("session").o("configOptions")["boolean"])
        }
    }

    @Test
    fun `an option round trip sends set_config_option and takes the options the agent answers with`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        val claude = fixture("claude")["sessionNew"]!!.jsonObject
        agent.on["session/new"] = { claude }
        agent.on["session/set_config_option"] = { p ->
            // The new model has fewer effort levels: the agent answers with every option as it now stands.
            val options = claude["configOptions"]!!.jsonArray.map { o ->
                if (o.jsonObject["id"]!!.jsonPrimitive.content == "model") JsonObject(o.jsonObject + ("currentValue" to p["value"]!!)) else o
            }
            buildJsonObject { put("configOptions", kotlinx.serialization.json.JsonArray(options)) }
        }
        val client = AcpClient(agent, backgroundScope, Host(), files = false, terminalAuth = false)
        client.start()
        client.initialize()
        val start = client.newSession("/w")
        val model = start.options.first { it.id == "model" }
        val after = client.setConfigOption(start.sessionId, model, "sonnet")!!
        val sent = agent.sent("session/set_config_option").single().params()
        assertEquals("model", sent.s("configId"))
        assertEquals("sonnet", sent.s("value"))
        assertNull(sent["type"])
        assertEquals("sonnet", after.first { it.id == "model" }.current)

        val fast = start.options.first { it.id == "fast" }
        client.setConfigOption(start.sessionId, fast, "true")
        val toggled = agent.sent("session/set_config_option").last().params()
        assertEquals("boolean", toggled.s("type"))
        assertEquals(JsonPrimitive(true), toggled["value"])
    }

    @Test
    fun `a legacy model list is set with session-set_model`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        agent.on["session/new"] = { fixture("kiro")["sessionNew"]!! }
        agent.on["session/set_model"] = { JsonObject(emptyMap()) }
        val client = AcpClient(agent, backgroundScope, Host(), files = false, terminalAuth = false)
        client.start()
        client.initialize()
        val start = client.newSession("/w")
        assertNull(client.setConfigOption(start.sessionId, start.options.single(), "claude-sonnet-4.5"))
        val sent = agent.sent("session/set_model").single().params()
        assertEquals("claude-sonnet-4.5", sent.s("modelId"))
        assertEquals(start.sessionId, sent.s("sessionId"))
    }

    @Test
    fun `a prompt carries the text first, then resource links, embedded files and pictures`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        val client = AcpClient(agent, backgroundScope, Host(), files = false, terminalAuth = false)
        client.start()
        client.initialize()
        client.prompt(
            "s1",
            listOf(
                AcpPromptBlock.Text("Look at @src/a.kt"),
                AcpPromptBlock.Link("file:///workspace/app/src/a.kt", "a.kt", "text/x-kotlin", 120),
                AcpPromptBlock.Resource("file:///workspace/app/README.md", "# App", "text/markdown"),
                AcpPromptBlock.Image("iVBORw0KGgo=", "image/png"),
            ),
        )
        val blocks = agent.sent("session/prompt").single().params()["prompt"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("text", "resource_link", "resource", "image"), blocks.map { it.s("type") })
        assertEquals("file:///workspace/app/src/a.kt", blocks[1].s("uri"))
        assertEquals("a.kt", blocks[1].s("name"))
        assertEquals("120", blocks[1].s("size"))
        assertEquals("# App", blocks[2].o("resource").s("text"))
        assertEquals("image/png", blocks[3].s("mimeType"))
        assertEquals("iVBORw0KGgo=", blocks[3].s("data"))
    }

    @Test
    fun `session-list pages through the agent's sessions and session-resume names the folder`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        agent.on["session/list"] = { p ->
            if (p["cursor"] == null) {
                buildJsonObject {
                    put("sessions", buildJsonArray { add(buildJsonObject { put("sessionId", "a"); put("cwd", "/w"); put("title", "Fix login"); put("updatedAt", "2026-12-07T10:00:00Z") }) })
                    put("nextCursor", "p2")
                }
            } else {
                buildJsonObject { put("sessions", buildJsonArray { add(buildJsonObject { put("sessionId", "b"); put("cwd", "/w") }) }) }
            }
        }
        agent.on["session/resume"] = { buildJsonObject { put("configOptions", fixture("claude")["sessionNew"]!!.jsonObject["configOptions"]!!) } }
        val client = AcpClient(agent, backgroundScope, Host(), files = false, terminalAuth = false)
        client.start()
        client.initialize()
        val first = client.listSessions("/w")
        assertEquals(listOf(AcpSessionInfo("a", "/w", "Fix login", "2026-12-07T10:00:00Z")), first.sessions)
        assertEquals("p2", first.next)
        val second = client.listSessions("/w", first.next)
        assertEquals("b", second.sessions.single().sessionId)
        assertNull(second.next)
        assertEquals("p2", agent.sent("session/list").last().params().s("cursor"))
        val resumed = client.resumeSession("a", "/w")
        assertEquals(5, resumed.options.size)
        assertEquals("/w", agent.sent("session/resume").single().params().s("cwd"))
    }

    @Test
    fun `terminal requests go to the host and its answers go back in the schema's shape`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        val created = CompletableDeferred<AcpTerminalRequest>()
        val host = object : Host() {
            override suspend fun createTerminal(sessionId: String, request: AcpTerminalRequest): String = "term-1".also { created.complete(request) }
            override suspend fun terminalOutput(sessionId: String, terminalId: String) = AcpTerminalOutput("ok\n", truncated = false, exit = AcpTerminalExit(0, null))
            override suspend fun waitForTerminalExit(sessionId: String, terminalId: String) = AcpTerminalExit(null, "SIGKILL")
        }
        val client = AcpClient(agent, backgroundScope, host, files = true, terminalAuth = true, terminals = true)
        client.start()
        client.initialize()
        val create = agent.call(
            7, "terminal/create",
            buildJsonObject {
                put("sessionId", "s1")
                put("command", "npm")
                put("args", buildJsonArray { add(JsonPrimitive("test")); add(JsonPrimitive("--")); add(JsonPrimitive("a b")) })
                put("env", buildJsonArray { add(buildJsonObject { put("name", "CI"); put("value", "1") }); add(buildJsonObject { put("name", "BAD NAME"); put("value", "x") }) })
                put("cwd", "/workspace/app")
                put("outputByteLimit", 1000)
            },
        )
        assertEquals("term-1", create.o("result").s("terminalId"))
        val request = created.await()
        assertEquals("npm test -- 'a b'", request.commandLine())
        assertEquals(mapOf("CI" to "1"), request.env)
        assertEquals(1000L, request.outputByteLimit)
        val output = agent.call(8, "terminal/output", buildJsonObject { put("sessionId", "s1"); put("terminalId", "term-1") }).o("result")
        assertEquals("ok\n", output.s("output"))
        assertEquals("0", output.o("exitStatus").s("exitCode"))
        val exit = agent.call(9, "terminal/wait_for_exit", buildJsonObject { put("sessionId", "s1"); put("terminalId", "term-1") }).o("result")
        assertEquals("SIGKILL", exit.s("signal"))
        // kill and release aren't implemented by this host: "method not found", as for any method not offered.
        val kill = agent.call(10, "terminal/kill", buildJsonObject { put("sessionId", "s1"); put("terminalId", "term-1") })
        assertEquals(AcpException.METHOD_NOT_FOUND.toString(), kill.o("error").s("code"))
    }

    @Test
    fun `without terminals on, terminal-create is method not found`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        val client = AcpClient(agent, backgroundScope, Host(), files = false, terminalAuth = false)
        client.start()
        client.initialize()
        val answer = agent.call(3, "terminal/create", buildJsonObject { put("sessionId", "s1"); put("command", "ls") })
        assertEquals(AcpException.METHOD_NOT_FOUND.toString(), answer.o("error").s("code"))
    }
}
