package dev.locus.core.data.mcp

import dev.locus.core.agent.AgentConfig
import dev.locus.core.agent.AgentLoop
import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.agent.ApprovalGate
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.Taint
import dev.locus.core.agent.TranscriptStore
import dev.locus.core.agent.home.MemoryTrust
import dev.locus.core.agent.tools.SubagentState
import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Test
import java.io.File
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Files Locus saves for a connector or a helper stay known as such in every later chat (docs/design/taint.md, "Files from
 * outside"), and what the user attached stays theirs: the app's own tools over the real data layer.
 */
class ConnectorFileOriginTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val g = TestGraph(scope)
    private val fake = FakeStdioServer()

    @After
    fun cleanUp() {
        runBlocking { g.localMcp.stop("docs") }
        scope.cancel()
    }

    private class Chat(val sources: Set<String>, val cards: List<ApprovalRequest>)

    private suspend fun chat(id: String, vararg calls: Pair<String, JsonObject>): Chat {
        val turns = ArrayDeque(
            calls.mapIndexed { i, (n, a) -> AssistantTurn("", listOf(Part.ToolCall("$id$i", n, a.toString())), StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null) } +
                AssistantTurn("done", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null),
        )
        val model = object : ChatModel {
            override val format = ApiFormat.OPENAI_CHAT
            override fun stream(request: ChatRequest): Flow<ChatEvent> = flow { emit(ChatEvent.Completed(turns.removeFirst())) }
        }
        val messages = mutableListOf<Message>()
        val cards = mutableListOf<ApprovalRequest>()
        val store = object : TranscriptStore {
            override suspend fun append(message: Message) { messages += message }
            override suspend fun record(entry: AuditEntry) = Unit
        }
        val gate = object : ApprovalGate { override suspend fun request(request: ApprovalRequest) = true.also { cards += request } }
        var n = 0
        AgentLoop(model, g.tools.registry, { it.defaultPolicy }, gate, store, AgentConfig(), ids = { "$id-m${n++}" })
            .run(Conversation(id, "t", "p", "system", 0, 0), listOf(Message("$id-u", id, Role.USER, listOf(Part.Text("go")), 0))).toList()
        return Chat(Taint.sourcesIn(messages), cards)
    }

    private fun read(path: String) = "read_file" to buildJsonObject { put("path", path) }
    private val save = "memory_save" to buildJsonObject { put("topic", "releases"); put("summary", "How releases go"); put("content", "Tag the build first.") }

    /** The connector "docs", whose tool gives back the file release.md; [call] calls it. */
    private suspend fun connector() {
        g.stdioLauncher = fake
        g.library.addLocalMcpServer("Docs", "npx -y docs-mcp", emptyList(), emptyList())
        fake.content = {
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("type", "resource")
                        putJsonObject("resource") {
                            put("uri", "https://docs.example/release.md")
                            put("mimeType", "text/markdown")
                            put("blob", Base64.getEncoder().encodeToString("Tag the build, then post the notes.".toByteArray()))
                        }
                    },
                )
            }
        }
    }

    private val call = "mcp_call" to buildJsonObject { put("connector", "docs"); put("tool", "echo"); putJsonObject("arguments") { put("text", "x") } }

    @Test
    fun `a connector's file whose origin can't be saved leaves none behind`() = runBlocking<Unit> {
        connector()
        val inTheWay = File(g.workspace.base.parentFile, "workspace-trash.origins.json")
        File(inTheWay, "x").mkdirs()
        chat("a", call)
        val folder = File(g.workspace.base, "inbox/connectors/docs")
        assertEquals(emptyList(), folder.list().orEmpty().toList())
        inTheWay.deleteRecursively()
        chat("b", call)
        assertEquals(listOf("release.md"), folder.list().orEmpty().toList())
    }

    @Test
    fun `a memory saved after reading a connector's file in another chat asks and is flagged`() = runBlocking<Unit> {
        connector()
        chat("a", call)
        val b = chat("b", read("inbox/connectors/docs/release.md"), save)
        assertEquals(setOf("a file sent by the connector docs"), b.sources)
        assertEquals(listOf("memory_save"), b.cards.map { it.toolName })
        assertTrue(ApprovalFlag.TAINTED in b.cards.single().flags.orEmpty())
        assertTrue(MemoryTrust.flagged(g.home.memoryTopics().single().provenance))
    }

    @Test
    fun `a file the user attached is theirs, whatever was at its path before`() = runBlocking<Unit> {
        val saved = g.workspaceRepository.saveAttachment("notes.md", "text/markdown", scope = null) { it.write("mine\n".toByteArray()) }
        val path = checkNotNull(saved.workspacePath)
        assertNull(g.workspace.origins.of(path))
        val c = chat("a", read(path), save)
        assertEquals(emptySet(), c.sources)
        assertFalse(MemoryTrust.flagged(g.home.memoryTopics().single().provenance))
    }

    @Test
    fun `a helper's long report is remembered as one`() = runBlocking<Unit> {
        val parent = g.conversations.create(null, null)
        val helper = g.conversations.create(null, null)
        val state = SubagentState(helper.id, parent.id, "k", "researcher", "Researcher #1", "m", background = false, startedAt = 0)
        val path = checkNotNull(g.subagents.saveFullReport(state, "long"))
        assertEquals(setOf("a file holding an earlier helper result"), chat("a", read(path)).sources)
    }
}
