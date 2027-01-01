package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.Part
import dev.locus.core.model.ProjectPolicy
import dev.locus.core.model.RememberedApproval
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A tool's permission changed while a task runs, through the runner and the real settings: a stricter choice counts
 * from the next call, in the chat, its helpers and a scheduled run, and for a call that was waiting for the user. A
 * looser one never loosens what the task started with.
 */
class PermissionChangedMidRunTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        toolPolicies = mapOf("write_file" to ToolPolicy.ALLOW, "agent_spawn" to ToolPolicy.ALLOW),
    )

    private fun TestScope.graph(s: AppSettings = settings) = TestGraph(backgroundScope, s, dispatcher = StandardTestDispatcher(testScheduler))

    private fun write(id: String, path: String = "$id.md") = ScriptedProvider.toolCall(id, "write_file", """{"path":"$path","content":"x"}""")

    private val spawn = ScriptedProvider.toolCall("s1", "agent_spawn", buildJsonObject { put("type", "coder"); put("task", TASK) }.toString())

    private fun body(request: HttpRequestData) = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    private fun TestGraph.chatRequests() = requests.filter { it.url.host == "llm.test" }

    /**
     * Answers each request with the last step whose call's result it holds: "" is the chat's first request, [TASK] the
     * helper's first. A step may change a setting before it gives its reply.
     */
    private fun TestGraph.replies(vararg steps: Pair<String, suspend () -> String>) {
        http = { request ->
            val sent = if (request.url.host == "llm.test") body(request) else ""
            // The helper's first request has its task as a message, not as the arguments of the chat's call.
            val step = steps.lastOrNull { (after, _) ->
                if (after == TASK) TASK in sent && "\"id\":\"s1\"" !in sent else after.isEmpty() || "\"tool_call_id\":\"$after\"" in sent
            }
            if (sent.isEmpty() || step == null) respond("", HttpStatusCode.NotFound)
            else respond(step.second(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }
    }

    private fun TestGraph.exists(name: String) = File(workspace.base, name).exists()

    private suspend fun TestGraph.result(chat: String, call: String): Part.ToolResult =
        conversations.history(chat).flatMap { it.toolResults }.single { it.callId == call }

    /** Sends a message and waits for the task to end, answering each card with [answer] once [onCard] ran. */
    private suspend fun TestScope.task(g: TestGraph, chat: String, answer: Boolean = true, onCard: suspend (String) -> Unit = {}): List<String> {
        val cards = mutableListOf<String>()
        g.runner
        runCurrent()
        g.runner.send(chat, "go")
        while (true) {
            val state = g.runner.states.first { s -> s[chat]?.let { it.approvals.isNotEmpty() || (!it.running && cards.size + g.chatRequests().size > 0) } == true }.getValue(chat)
            val card = state.approvals.firstOrNull() ?: break
            cards += card.callId
            onCard(card.callId)
            g.runner.answer(card.callId, answer)
            runCurrent()
        }
        return cards
    }

    private suspend fun TestGraph.chat(project: String? = null) = conversations.create(ScriptedProvider.config.id, project).id

    private suspend fun TestGraph.set(tool: String, policy: ToolPolicy) { settingsRepository.setToolPolicy(tool, policy) }

    @Test
    fun `a tool set to Deny is refused from the next call`() = runTest {
        val g = graph()
        g.replies("" to { write("a") }, "a" to { g.set("write_file", ToolPolicy.DENY); write("b") }, "b" to { ScriptedProvider.text("done") })
        val chat = g.chat()
        assertEquals(emptyList(), task(g, chat))
        assertTrue(g.exists("a.md"))
        assertFalse(g.exists("b.md"), "set to Deny before this call")
        assertEquals(ApprovalDecision.POLICY_DENIED, g.result(chat, "b").decision)
        // The model's tool list is the chat's: the same in every request.
        val lists = g.chatRequests().map { Json.parseToJsonElement(body(it)).jsonObject["tools"].toString() }
        assertEquals(3, lists.size)
        assertEquals(1, lists.toSet().size)
    }

    @Test
    fun `a tool set to Ask asks from the next call`() = runTest {
        val g = graph()
        g.replies("" to { write("a") }, "a" to { g.set("write_file", ToolPolicy.ASK); write("b") }, "b" to { ScriptedProvider.text("done") })
        assertEquals(listOf("b"), task(g, g.chat(), answer = false))
        assertFalse(g.exists("b.md"))
    }

    @Test
    fun `a project's own permission set to Deny counts from the next call`() = runTest {
        val g = graph()
        val project = assertNotNull(g.projects.create("Garden"))
        g.replies(
            "" to { write("a") },
            "a" to { g.projects.setPolicy(project.id, ProjectPolicy(toolPolicies = mapOf("write_file" to ToolPolicy.DENY))); write("b") },
            "b" to { ScriptedProvider.text("done") },
        )
        val chat = g.chat(project.id)
        task(g, chat)
        assertTrue(g.exists("projects/garden/a.md"))
        assertFalse(g.exists("projects/garden/b.md"))
        assertEquals(ApprovalDecision.POLICY_DENIED, g.result(chat, "b").decision)
    }

    @Test
    fun `a helper that is already working follows the change`() = runTest {
        val g = graph()
        g.replies(
            "" to { spawn },
            TASK to { write("a") },
            "a" to { g.set("write_file", ToolPolicy.DENY); write("b") },
            "b" to { ScriptedProvider.text("helper done") },
            "s1" to { ScriptedProvider.text("done") },
        )
        val chat = g.chat()
        task(g, chat)
        assertTrue(g.exists("a.md"), g.conversations.history(chat).toString())
        assertFalse(g.exists("b.md"))
        val helper = g.conversations.helpers(chat).single().id
        assertEquals(ApprovalDecision.POLICY_DENIED, g.result(helper, "b").decision)
    }

    @Test
    fun `a scheduled run follows the change`() = runTest {
        val g = graph()
        g.workspace.resolve("notes.md").writeText("hello")
        val read = { id: String -> ScriptedProvider.toolCall(id, "read_file", """{"path":"notes.md"}""") }
        g.replies("" to { read("a") }, "a" to { g.set("read_file", ToolPolicy.DENY); read("b") }, "b" to { ScriptedProvider.text("done") })
        val chat = g.chat()
        g.runner
        runCurrent()
        g.runner.runInBackground(chat, "go")
        assertFalse(g.result(chat, "a").isError)
        assertEquals(ApprovalDecision.POLICY_DENIED, g.result(chat, "b").decision)
    }

    @Test
    fun `a call that was waiting when its tool was set to Deny doesn't run`() = runTest {
        val g = graph(settings.copy(toolPolicies = mapOf("write_file" to ToolPolicy.ASK)))
        g.replies("" to { write("a") }, "a" to { ScriptedProvider.text("done") })
        val chat = g.chat()
        assertEquals(listOf("a"), task(g, chat) { g.set("write_file", ToolPolicy.DENY) })
        assertFalse(g.exists("a.md"))
        assertEquals(ApprovalDecision.POLICY_DENIED, g.result(chat, "a").decision)
    }

    @Test
    fun `a helper's call that was waiting when its tool was set to Deny doesn't run`() = runTest {
        val g = graph(settings.copy(toolPolicies = mapOf("write_file" to ToolPolicy.ASK, "agent_spawn" to ToolPolicy.ALLOW)))
        g.replies("" to { spawn }, TASK to { write("a") }, "a" to { ScriptedProvider.text("helper done") }, "s1" to { ScriptedProvider.text("done") })
        val chat = g.chat()
        assertEquals(listOf("a"), task(g, chat) { g.set("write_file", ToolPolicy.DENY) })
        assertFalse(g.exists("a.md"))
        assertEquals(ApprovalDecision.POLICY_DENIED, g.result(g.conversations.helpers(chat).single().id, "a").decision)
    }

    @Test
    fun `a tool set to Allow keeps the stricter choice the task started with`() = runTest {
        val g = graph(settings.copy(toolPolicies = mapOf("write_file" to ToolPolicy.DENY)))
        g.replies("" to { write("a") }, "a" to { g.set("write_file", ToolPolicy.ALLOW); write("b") }, "b" to { ScriptedProvider.text("done") })
        val chat = g.chat()
        task(g, chat)
        assertFalse(g.exists("b.md"))
        // The next message starts with the new choice.
        g.replies("" to { write("c") }, "c" to { ScriptedProvider.text("done") })
        assertEquals(emptyList(), task(g, chat))
        assertTrue(g.exists("c.md"))
    }

    @Test
    fun `a project deleted while its task runs takes none of its permissions back`() = runTest {
        val g = graph()
        val project = assertNotNull(g.projects.create("Garden"))
        g.projects.setPolicy(project.id, ProjectPolicy(toolPolicies = mapOf("write_file" to ToolPolicy.DENY)))
        g.replies("" to { write("a") }, "a" to { g.projects.delete(project.id); write("b") }, "b" to { ScriptedProvider.text("done") })
        val chat = g.chat(project.id)
        task(g, chat)
        assertEquals(ApprovalDecision.POLICY_DENIED, g.result(chat, "b").decision)
        assertFalse(g.exists("projects/garden/b.md"))
    }

    @Test
    fun `a helper started after the project was deleted or the tool set to Allow may do no more than its task`() = runTest {
        for (deleted in listOf(true, false)) {
            val g = graph(if (deleted) settings else settings.copy(toolPolicies = settings.toolPolicies + ("write_file" to ToolPolicy.DENY)))
            val project = assertNotNull(g.projects.create("Garden"))
            if (deleted) g.projects.setPolicy(project.id, ProjectPolicy(toolPolicies = mapOf("write_file" to ToolPolicy.DENY)))
            g.replies(
                "" to { write("a") },
                "a" to { if (deleted) g.projects.delete(project.id) else g.set("write_file", ToolPolicy.ALLOW); spawn },
                TASK to { write("b") },
                "b" to { ScriptedProvider.text("helper done") },
                "s1" to { ScriptedProvider.text("done") },
            )
            val chat = g.chat(project.id)
            task(g, chat)
            assertEquals(ApprovalDecision.POLICY_DENIED, g.result(g.conversations.helpers(chat).single().id, "b").decision, "deleted: $deleted")
        }
    }

    @Test
    fun `a remembered approval taken back while the task runs asks again at the next call`() = runTest {
        val rule = RememberedApproval("r1", "write_file", ApprovalScopeKind.FOLDER, "notes", createdAt = 0, expiresAt = Long.MAX_VALUE)
        val g = graph(settings.copy(toolPolicies = mapOf("write_file" to ToolPolicy.ASK), rememberedApprovals = listOf(rule)))
        g.replies(
            "" to { write("a", "notes/a.md") },
            "a" to { g.settingsRepository.revokeRememberedApproval("r1"); write("b", "notes/b.md") },
            "b" to { ScriptedProvider.text("done") },
        )
        assertEquals(listOf("b"), task(g, g.chat(), answer = false))
        assertTrue(g.exists("notes/a.md"))
        assertFalse(g.exists("notes/b.md"))
    }

    private companion object {
        const val TASK = "Write two short garden notes, a.md and b.md, in the workspace, then report the paths you wrote."
    }
}
