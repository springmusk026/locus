package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.o
import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import dev.locus.core.data.acp.FakeAcpAgent.Companion.s
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The ACP client against a scripted agent over an in-memory transport (docs/design/external-agents.md, "Tests"). */
class AcpClientTest {
    private class Host : AcpClientHost {
        val updates = mutableListOf<AcpUpdate>()
        var choice: CompletableDeferred<String?> = CompletableDeferred()
        val writes = mutableListOf<Pair<String, String>>()
        override fun onUpdate(sessionId: String, update: AcpUpdate) {
            updates += update
        }
        override suspend fun requestPermission(request: AcpPermissionRequest): String? = choice.await()
        override suspend fun readTextFile(sessionId: String, path: String, line: Int?, limit: Int?) = "text of $path"
        override suspend fun writeTextFile(sessionId: String, path: String, content: String) {
            writes += path to content
        }
    }

    @Test
    fun `initialize speaks version 1 and advertises files only when asked`() = runTest {
        for (files in listOf(true, false)) {
            val agent = FakeAcpAgent(backgroundScope)
            val client = AcpClient(agent, backgroundScope, Host(), files = files, terminalAuth = files)
            client.start()
            val info = client.initialize()
            val sent = agent.sent("initialize").single().params()
            assertEquals(1, sent["protocolVersion"]!!.jsonPrimitive.content.toInt())
            val caps = sent.o("clientCapabilities")
            assertEquals(files.toString(), caps.o("fs").s("readTextFile"))
            assertEquals(files.toString(), caps.o("fs").s("writeTextFile"))
            assertEquals("false", caps.s("terminal"))
            assertEquals(files.toString(), caps.o("auth").s("terminal"))
            assertEquals("fake", info.name)
        }
    }

    @Test
    fun `another protocol version is refused`() = runTest {
        val agent = FakeAcpAgent(backgroundScope).apply { version = 2 }
        val client = AcpClient(agent, backgroundScope, Host(), files = false, terminalAuth = false)
        client.start()
        val e = assertFailsWith<AcpVersionException> { client.initialize() }
        assertEquals(2, e.version)
    }

    @Test
    fun `an unknown method gets method-not-found, and fs methods too when files are off`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        val client = AcpClient(agent, backgroundScope, Host(), files = false, terminalAuth = false)
        client.start()
        val unknown = agent.call(7, "terminal/create", buildJsonObject { put("sessionId", "s1"); put("command", "ls") })
        assertEquals(-32601, unknown["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
        val read = agent.call(8, "fs/read_text_file", buildJsonObject { put("sessionId", "s1"); put("path", "/workspace/a") })
        assertEquals(-32601, read["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `fs requests reach the host when files are on`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        val host = Host()
        val client = AcpClient(agent, backgroundScope, host, files = true, terminalAuth = false)
        client.start()
        val read = agent.call(1, "fs/read_text_file", buildJsonObject { put("sessionId", "s1"); put("path", "/workspace/a.txt") })
        assertEquals("text of /workspace/a.txt", read["result"]!!.jsonObject["content"]!!.jsonPrimitive.content)
        val write = agent.call(2, "fs/write_text_file", buildJsonObject { put("sessionId", "s1"); put("path", "/workspace/b.txt"); put("content", "hi") })
        assertTrue(write["result"] is JsonObject)
        assertEquals(listOf("/workspace/b.txt" to "hi"), host.writes)
        val bad = agent.call(3, "fs/write_text_file", buildJsonObject { put("sessionId", "s1"); put("path", "/workspace/b.txt") })
        assertEquals(-32602, bad["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `malformed lines are skipped, a bad request gets invalid-request, and the session goes on`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        val host = Host()
        val client = AcpClient(agent, backgroundScope, host, files = false, terminalAuth = false)
        client.start()
        agent.line("Welcome to zsh!")
        agent.line("{not json")
        agent.line("[1,2,3]")
        val bad = agent.call(5, "session/request_permission", buildJsonObject { put("sessionId", "s1") })
        assertEquals(-32602, bad["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
        agent.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", 9); put("method", "x"); put("params", JsonPrimitive(3)) })
        client.initialize()
        assertEquals(3, client.connection.noise)
        val invalid = agent.received.first { it["id"]?.jsonPrimitive?.content == "9" }
        assertEquals(-32600, invalid["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `streaming updates arrive in order and the prompt returns its stop reason`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        val host = Host()
        val client = AcpClient(agent, backgroundScope, host, files = false, terminalAuth = false)
        client.start()
        client.initialize()
        val session = client.newSession("/workspace")
        assertEquals("s1", session.sessionId)
        assertEquals(buildJsonArray { }, agent.sent("session/new").single().params()["mcpServers"])
        assertEquals(AcpStopReason.END_TURN, client.prompt("s1", "hi"))
        assertEquals(listOf("Hello", ", world"), host.updates.map { (it as AcpUpdate.AgentText).text })
    }

    @Test
    fun `a permission request is answered with the option the user picked, or cancelled`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        val host = Host()
        val client = AcpClient(agent, backgroundScope, host, files = false, terminalAuth = false)
        client.start()
        val params = buildJsonObject {
            put("sessionId", "s1")
            put("toolCall", buildJsonObject { put("toolCallId", "t1"); put("title", "Run tests") })
            put(
                "options",
                buildJsonArray {
                    add(buildJsonObject { put("optionId", "yes"); put("name", "Allow"); put("kind", "allow_once") })
                    add(buildJsonObject { put("optionId", "no"); put("name", "Reject"); put("kind", "reject_once") })
                },
            )
        }
        host.choice.complete("yes")
        val chosen = agent.call(1, "session/request_permission", params)
        assertEquals("selected", chosen["result"]!!.o("outcome").s("outcome"))
        assertEquals("yes", chosen["result"]!!.o("outcome").s("optionId"))
        host.choice = CompletableDeferred<String?>().also { it.complete(null) }
        val cancelled = agent.call(2, "session/request_permission", params)
        assertEquals("cancelled", cancelled["result"]!!.o("outcome").s("outcome"))
        assertNull(cancelled["result"]!!.o("outcome")["optionId"])
    }

    @Test
    fun `cancel_request cancels a waiting request with request-cancelled`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        val client = AcpClient(agent, backgroundScope, Host(), files = false, terminalAuth = false)
        client.start()
        val params = buildJsonObject {
            put("sessionId", "s1")
            put("toolCall", buildJsonObject { put("toolCallId", "t1") })
            put("options", buildJsonArray { })
        }
        val answer = backgroundScope.async { agent.call(4, "session/request_permission", params) }
        kotlinx.coroutines.yield()
        agent.send(buildJsonObject { put("jsonrpc", "2.0"); put("method", "\$/cancel_request"); put("params", buildJsonObject { put("requestId", 4) }) })
        assertEquals(-32800, answer.await()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `an agent that exits mid-request fails it with how it ended`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        agent.on["session/prompt"] = {
            exit(159, "Bad system call")
            null
        }
        val client = AcpClient(agent, backgroundScope, Host(), files = false, terminalAuth = false)
        client.start()
        val e = assertFailsWith<AcpClosedException> { client.prompt("s1", "hi") }
        assertEquals(AcpEnd.Exited(159), e.end)
        assertEquals("Bad system call", e.stderrTail)
        assertFalse(client.connection.isOpen)
        assertIs<ExternalProblem.BadSystemCall>(ExternalAgentSession.problemOf(e.end, e.stderrTail))
    }

    @Test
    fun `an agent error keeps its code`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        agent.on["session/new"] = { _ ->
            error(received.last()["id"]!!, -32000, "Authentication required")
            null
        }
        val client = AcpClient(agent, backgroundScope, Host(), files = false, terminalAuth = false)
        client.start()
        val e = assertFailsWith<AcpException> { client.newSession("/workspace") }
        assertEquals(AcpException.AUTH_REQUIRED, e.code)
    }

    /** Kiro 3.8.2 on the phone, answering a prompt from a suspended account (request id made up). */
    private val kiroSuspended = "Your User ID is temporarily suspended. We detected unusual user activity and locked it as a security precaution. " +
        "To restore access, please contact our support team to verify your identity: https://support.aws.amazon.com/#/contacts/kiro (Request ID: 00000000-0000-4000-8000-000000000000)"

    @Test
    fun `only a -32000 about signing in reads as one`() {
        val data = buildJsonObject { put("errorType", "TemporarilySuspendedError"); put("retryErrorType", "CLIENT_ERROR"); put("requestId", "00000000-0000-4000-8000-000000000000") }
        assertFalse(AcpException(AcpException.AUTH_REQUIRED, kiroSuspended, data).mentionsSignIn)
        assertTrue(AcpException(AcpException.AUTH_REQUIRED, "Authentication required").mentionsSignIn)
        assertTrue(AcpException(AcpException.AUTH_REQUIRED, "Not logged in. Run /login").mentionsSignIn)
        assertTrue(AcpException(AcpException.AUTH_REQUIRED, "Error", buildJsonObject { put("reason", "auth_required") }).mentionsSignIn)
        assertEquals("https://support.aws.amazon.com/#/contacts/kiro", ExternalFailure(kiroSuspended, "hi").link)
        assertNull(ExternalFailure("Quota exceeded", "hi").link)
    }

    @Test
    fun `an agent's last stderr is kept even when it comes after its stdout closed`() = kotlinx.coroutines.runBlocking {
        // Kiro on the phone: the banner showed its start-up warning and not the line saying why it died, written last.
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val stderr = java.io.PipedOutputStream()
            val process = object : dev.locus.core.data.mcp.StdioProcess {
                override val stdin = java.io.ByteArrayOutputStream()
                override val stdout = java.io.ByteArrayInputStream(ByteArray(0))
                override val stderr = java.io.PipedInputStream(stderr)
                override val isAlive = false
                override val exitCode: Int? = 1
                override suspend fun stop() = Unit
            }
            stderr.write("Warning: first\n".toByteArray())
            val transport = StreamTransport(process, scope)
            val client = AcpClient(transport, scope, Host(), files = false, terminalAuth = false)
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                kotlinx.coroutines.delay(300)
                stderr.write("terminate called after throwing an instance of 'std::system_error'\n".toByteArray())
                stderr.close()
            }
            client.start()
            val end = kotlinx.coroutines.withTimeout(5_000) { client.connection.awaitEnd() }
            assertEquals(AcpEnd.Exited(1), end)
            assertTrue("terminate called" in client.stderrTail(), client.stderrTail())
        } finally {
            scope.cancel()
        }
    }
}
