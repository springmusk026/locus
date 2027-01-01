package dev.locus.core.data.mcp

import dev.locus.core.agent.AgentConfig
import dev.locus.core.agent.AgentLoop
import dev.locus.core.agent.ApprovalGate
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.ReviewContext
import dev.locus.core.agent.ReviewVerdict
import dev.locus.core.agent.ReviewerSetup
import dev.locus.core.agent.Taint
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolProgress
import dev.locus.core.agent.ToolRegistry
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.ToolReviewer
import dev.locus.core.agent.TranscriptStore
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.agent.Verdict
import dev.locus.core.agent.home.Connector
import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Envelopes
import dev.locus.core.model.McpResources
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.Role
import dev.locus.core.model.ToolExtra
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.TestGraph
import io.modelcontextprotocol.kotlin.sdk.types.Progress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Reading what a connector linked to, and how far a slow call is (docs/design/mcp-connectors.md, "Reading a linked file", "Slow calls"). */
class McpResourceToolTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val g = TestGraph(scope)
    private val servers = mutableListOf<FakeHttpMcpServer>()
    private val reader get() = g.tools.registry[McpResources.TOOL]!!

    @After
    fun tearDown() {
        servers.forEach { it.close() }
        scope.cancel()
    }

    private val note = "notes://today"
    private fun textOf(uri: String, text: String): JsonElement = buildJsonArray {
        add(buildJsonObject { put("uri", uri); put("mimeType", "text/plain"); put("text", text) })
    }
    private fun linkTo(uri: String): JsonElement = buildJsonArray {
        add(buildJsonObject { put("type", "resource_link"); put("uri", uri); put("name", "Today") })
    }

    private suspend fun server(speaks: Speaks = Speaks.OLD, id: String = "docs"): FakeHttpMcpServer = FakeHttpMcpServer(speaks).also {
        servers += it
        it.resources = mapOf(note to textOf(note, "Buy milk"))
        it.call = { _, _ -> linkTo(note) }
        g.home.addConnector(Connector(id = id, kind = "mcp", name = "Docs", description = "d", baseUrl = it.url, auth = Connector.Auth("none"), createdBy = "user"))
    }

    private fun args(uri: String = note, connector: String = "docs") = JsonObject(mapOf("connector" to JsonPrimitive(connector), "uri" to JsonPrimitive(uri)))

    private suspend fun <T> chat(id: String = "chat-1", progress: ((ToolProgress?) -> Unit)? = null, block: suspend () -> T): T =
        withContext(ToolCallContext(id, "c1", 0, null, progress = progress)) { block() }

    private suspend fun callDocs(): ToolResult = g.tools.registry["mcp_call"]!!.execute(
        JsonObject(mapOf("connector" to JsonPrimitive("docs"), "tool" to JsonPrimitive("echo"), "arguments" to buildJsonObject { put("text", "x") })),
    )

    // ---- Linked files

    @Test
    fun `a linked file is read through its own server, old and new, without asking`() = runBlocking<Unit> {
        for (speaks in listOf(Speaks.OLD, Speaks.NEW)) {
            val server = server(speaks)
            g.mcp.forget("docs")
            chat {
                val linked = callDocs().content
                assertTrue(McpResources.TOOL in linked, linked)
                assertFalse(McpResources.TOOL in Envelopes.strip(linked), "the user's step row doesn't show it")
                assertNull(reader.mustConfirm(args()))
                assertTrue(reader.isObservation(args()))
                val read = reader.execute(args())
                assertTrue("Buy milk" in read.content, read.content)
                assertTrue(UntrustedContent.isMarked(read.content) && Taint.isSource(McpResources.TOOL, read.content))
                assertTrue(read.extras.any { it is ToolExtra.File }, "kept in the workspace as an embedded file is")
            }
            assertEquals("resources/read", server.methods.last(), speaks.name)
        }
    }

    @Test
    fun `any other address asks the user first, and so does a link from another chat or connector`() = runBlocking<Unit> {
        server()
        server(id = "other")
        chat { callDocs() }
        chat {
            assertNotNull(reader.mustConfirm(args("notes://today?secret=1")))
            assertFalse(reader.isObservation(args("notes://today?secret=1")))
            assertNotNull(reader.mustConfirm(args(connector = "other")))
        }
        chat("chat-2") { assertNotNull(reader.mustConfirm(args())) }
    }

    /** A run whose agent asks for an address the connector never gave, with a reviewer that allows everything; the calls the user was asked about. */
    private suspend fun made(mode: ReviewerMode): Pair<Int, List<ApprovalRequest>> {
        val turns = ArrayDeque(
            listOf(
                AssistantTurn("", listOf(Part.ToolCall("call1", McpResources.TOOL, args().toString())), StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null),
                AssistantTurn("Done.", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null),
            ),
        )
        val model = object : ChatModel {
            override val format = ApiFormat.OPENAI_CHAT
            override fun stream(request: ChatRequest) = flow<ChatEvent> { emit(ChatEvent.Completed(turns.removeFirst())) }
        }
        val asked = mutableListOf<ApprovalRequest>()
        val gate = object : ApprovalGate {
            override suspend fun request(request: ApprovalRequest) = false.also { asked += request }
        }
        val store = object : TranscriptStore {
            override suspend fun append(message: Message) = Unit
            override suspend fun record(entry: AuditEntry) = Unit
        }
        var reviewed = 0
        val reviewer = object : ToolReviewer {
            override suspend fun review(ctx: ReviewContext) = ReviewVerdict(Verdict.ALLOW, "fine", model = "m").also { reviewed++ }
        }
        var id = 0
        AgentLoop(
            model, ToolRegistry(listOf(reader)), { ToolPolicy.ALLOW }, gate, store,
            AgentConfig(reviewer = ReviewerSetup(reviewer, mode, allowOutward = true)), ids = { "id${id++}" }, askedByChoice = { false },
        ).run(Conversation("c", "t", "p", "system", 0, 0), listOf(Message("u", "c", Role.USER, listOf(Part.Text("read my notes")), 0))).toList()
        return reviewed to asked
    }

    @Test
    fun `in Auto an address the connector never gave goes to the reviewer`() = runBlocking<Unit> {
        val server = server()
        assertEquals(1 to emptyList(), made(ReviewerMode.AUTO))
        assertEquals("resources/read", server.methods.last())
    }

    @Test
    fun `outside Auto such an address always asks the user, whatever the reviewer says`() = runBlocking<Unit> {
        val server = server()
        for (mode in listOf(ReviewerMode.OFF, ReviewerMode.REVIEW_ASKS, ReviewerMode.REVIEW_ALL_BUT_READS)) {
            assertEquals(1, made(mode).second.size, mode.name)
        }
        assertFalse("resources/read" in server.methods)
    }

    @Test
    fun `a server without resources isn't asked, and its links carry no note`() = runBlocking<Unit> {
        val server = server().apply { resources = null }
        chat {
            assertFalse(McpResources.TOOL in callDocs().content)
            val e = assertFailsWith<ToolException> { reader.execute(args()) }
            assertFalse(UntrustedContent.isMarked(e.message.orEmpty()), e.message)
        }
        assertFalse("resources/read" in server.methods)
    }

    @Test
    fun `a file the server can't find is the server's own error, marked`() = runBlocking<Unit> {
        server()
        val e = assertFailsWith<ToolException> { chat { reader.execute(args("notes://gone")) } }
        assertTrue(UntrustedContent.isMarked(e.message.orEmpty()) && "not found" in e.message.orEmpty(), e.message)
    }

    @Test
    fun `a missing connector or address is said before anything is asked or sent`() = runBlocking<Unit> {
        val server = server()
        assertNotNull(reader.precheck(args(connector = "gone")))
        assertNotNull(reader.precheck(args(uri = " ")))
        assertNull(reader.precheck(args()))
        assertEquals(emptyList(), server.methods)
    }

    // ---- Progress

    private fun progressFor(params: JsonObject, done: Int, message: String) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", "notifications/progress")
        putJsonObject("params") {
            put("progressToken", params["_meta"]!!.jsonObject["progressToken"]!!)
            put("progress", done)
            put("total", 10)
            put("message", message)
        }
    }

    @Test
    fun `a call's progress reaches the live line, never the model, and goes when the call ends`() = runBlocking<Unit> {
        for (speaks in listOf(Speaks.OLD, Speaks.NEW)) {
            server(speaks).call = { params, notify ->
                notify(progressFor(params, 4, "Reading pages"))
                FakeHttpMcpServer.content("done")
            }
            g.mcp.forget("docs")
            val seen = CopyOnWriteArrayList<ToolProgress?>()
            val result = chat(progress = { seen += it }) { callDocs() }
            assertEquals(listOf(ToolProgress("Docs", 40, "Reading pages"), null), seen.toList(), speaks.name)
            assertFalse("Reading pages" in result.content)
        }
    }

    @Test
    fun `nobody watching, the server isn't asked for progress`() = runBlocking<Unit> {
        val server = server()
        callDocs()
        assertFalse("progressToken" in server.asked.last { it.method == "tools/call" }.params.toString())
    }

    @Test
    fun `progress is cleaned, without secrets, not too often, and not after the end`() {
        val seen = mutableListOf<ToolProgress?>()
        var now = 0L
        val progress = McpProgress("Docs", { seen += it }, { it.replace("sk-1234", "[secret]") }, { now })
        val tell = progress.options.onProgress!!
        tell(Progress(1.0, null, "key sk-1\u200B234\n" + "x".repeat(500)))
        now = 100
        tell(Progress(2.0, null, "too soon"))
        now = 700
        tell(Progress(30.0, 20.0, " "))
        now = 1_400
        tell(Progress(3.0, 0.0, null))
        progress.end()
        now = 9_000
        tell(Progress(4.0, null, "late"))
        val first = seen.first()!!.message!!
        assertTrue(first.startsWith("key [secret]") && '\n' !in first && first.length <= 130, first)
        assertEquals(listOf(ToolProgress("Docs", 100, null), ToolProgress("Docs", null, null), null), seen.drop(1))
    }
}
