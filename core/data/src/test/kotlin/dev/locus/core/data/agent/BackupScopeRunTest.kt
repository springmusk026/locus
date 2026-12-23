package dev.locus.core.data.agent

import dev.locus.core.model.Workflow
import dev.locus.core.agent.workflow.WorkflowRender
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.BackupLimit
import dev.locus.core.model.BackupUse
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A project's and a chat's backup choice (#850) in real runs: the chat's model is out of credit, and the user's list
 * has another company's model first, then another model of the chat's own provider. Use my list moves to the other
 * company; Same provider only tries only the provider's own; None calls no other model, and the failure says why.
 */
class BackupScopeRunTest {
    private val primary = ScriptedProvider.config
    private val other = ProviderConfig("other", "Other", ApiFormat.OPENAI_CHAT, "https://other.test/v1", "other-model", requiresKey = false)
    private val settings = AppSettings(
        providers = listOf(primary, other), defaultProviderId = primary.id,
        fallbackModels = listOf(ModelRef(other.id, other.model), ModelRef(primary.id, "test-mini")),
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        toolPolicies = mapOf("agent_spawn" to ToolPolicy.ALLOW),
    )

    private val outOfCredit = """{"error":{"message":"Your credit balance is too low.","type":"billing_error"}}"""

    private fun body(request: HttpRequestData) = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    private fun HttpRequestData.isChat() = url.encodedPath.endsWith("/chat/completions")

    /** "host model" of every chat request, in order. */
    private fun TestGraph.calls(): List<String> = requests.filter { it.isChat() }.map {
        "${it.url.host} ${Json.parseToJsonElement(body(it)).jsonObject.getValue("model").jsonPrimitive.content}"
    }

    /**
     * A graph whose own provider is out of credit on every model, and whose other company answers [answer]. With
     * [mini] the same provider's second model answers too, else it's out of credit as well.
     */
    private fun TestScope.graph(answer: String = "From the other company.", mini: String? = null): TestGraph {
        val g = TestGraph(backgroundScope, settings)
        g.http = { request ->
            val sent = if (request.isChat()) body(request) else ""
            when {
                !request.isChat() -> respond("", HttpStatusCode.NotFound)
                request.url.host == "other.test" -> respond(ScriptedProvider.text(answer), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                mini != null && "\"test-mini\"" in sent -> respond(ScriptedProvider.text(mini), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                else -> respond(outOfCredit, HttpStatusCode.PaymentRequired, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        return g
    }

    /** A chat in a new project whose choice is [project], with [chat] as its own. */
    private suspend fun TestGraph.projectChat(project: BackupUse, chat: BackupUse = BackupUse.LIST): String {
        val p = assertNotNull(projects.create("Garden"))
        settingsRepository.setProjectBackupUse(p.id, project)
        val id = conversations.create(primary.id, projectId = p.id).id
        settingsRepository.setChatBackupUse(id, chat)
        return id
    }

    /** The chat's state once its run ended: with an error, or with a reply. */
    private suspend fun TestGraph.ended(chat: String): RunState = runner.states.first { states ->
        states[chat]?.let { !it.running && (it.error != null || conversations.history(chat).lastOrNull()?.role == Role.ASSISTANT) } == true
    }.getValue(chat)

    @Test
    fun `use my list moves to the other company`() = runTest {
        val g = graph()
        val chat = g.projectChat(BackupUse.LIST)
        runCurrent()

        g.runner.send(chat, "hello")
        val done = g.ended(chat)

        assertNull(done.error)
        assertEquals(listOf("llm.test test-model", "other.test other-model"), g.calls())
    }

    @Test
    fun `same provider only tries the provider's own models, and says the others were left out`() = runTest {
        val g = graph()
        val chat = g.projectChat(BackupUse.SAME_PROVIDER)
        runCurrent()

        g.runner.send(chat, "hello")
        val done = g.ended(chat)

        assertEquals(listOf("llm.test test-model", "llm.test test-mini"), g.calls())
        val limit = BackupLimit(BackupUse.SAME_PROVIDER, byChat = false)
        assertEquals(limit, done.failure?.backupLimit)
        assertTrue(done.error.orEmpty().endsWith(BackupLimit.SEPARATOR + limit.english), done.error)
    }

    @Test
    fun `same provider only, answered by the provider's other model`() = runTest {
        val g = graph(mini = "From the smaller model.")
        val chat = g.projectChat(BackupUse.SAME_PROVIDER)
        runCurrent()

        g.runner.send(chat, "hello")
        val done = g.ended(chat)

        assertNull(done.error)
        assertEquals("From the smaller model.", g.conversations.history(chat).last().text)
    }

    @Test
    fun `none never calls another model, and the failure carries why`() = runTest {
        val g = graph()
        val chat = g.projectChat(BackupUse.NONE)
        runCurrent()

        g.runner.send(chat, "hello")
        val done = g.ended(chat)

        assertEquals(listOf("llm.test test-model"), g.calls())
        val limit = BackupLimit(BackupUse.NONE, byChat = false)
        assertEquals(limit, done.failure?.backupLimit)
        assertTrue("credit" in done.error.orEmpty(), done.error)
        assertTrue(done.error.orEmpty().endsWith(limit.english), done.error)
    }

    @Test
    fun `a chat narrows its project and is named as the reason`() = runTest {
        val g = graph()
        val chat = g.projectChat(BackupUse.SAME_PROVIDER, chat = BackupUse.NONE)
        runCurrent()

        g.runner.send(chat, "hello")
        val done = g.ended(chat)

        assertEquals(listOf("llm.test test-model"), g.calls())
        assertEquals(BackupLimit(BackupUse.NONE, byChat = true), done.failure?.backupLimit)
    }

    @Test
    fun `backups turned off mid-run apply to the switch that comes after, and the failure says why`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val search = ScriptedProvider.toolCall("m1", "memory_search", """{"query":"coffee"}""")
        lateinit var chat: String
        g.http = { request ->
            val sent = if (request.isChat()) body(request) else ""
            when {
                !request.isChat() -> respond("", HttpStatusCode.NotFound)
                request.url.host == "other.test" -> respond(ScriptedProvider.text("From the other company."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                // The first step calls a tool; before the next step, the user turns this chat's backups off.
                "\"tool_call_id\":\"m1\"" !in sent -> {
                    g.settingsRepository.setChatBackupUse(chat, BackupUse.NONE)
                    respond(search, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                }
                else -> respond(outOfCredit, HttpStatusCode.PaymentRequired, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        chat = g.conversations.create(primary.id).id
        runCurrent()

        g.runner.send(chat, "what do you know about my coffee?")
        val done = g.ended(chat)

        assertEquals(listOf("llm.test test-model", "llm.test test-model"), g.calls())
        val limit = BackupLimit(BackupUse.NONE, byChat = true)
        assertEquals(limit, done.failure?.backupLimit)
        assertTrue(done.error.orEmpty().endsWith(limit.english), done.error)
    }

    @Test
    fun `a plan run on another model of the provider follows a project with none`() = runTest {
        val g = graph()
        val chat = g.projectChat(BackupUse.NONE)
        g.conversations.appendUserMessage(chat, "plan the garden beds")
        g.conversations.setPlanMode(chat, true)
        runCurrent()

        g.runner.approvePlan(chat, ModelRef(primary.id, "test-big"))
        val done = g.ended(chat)

        assertEquals(listOf("llm.test test-big"), g.calls())
        assertEquals(BackupLimit(BackupUse.NONE, byChat = false), done.failure?.backupLimit)
    }

    @Test
    fun `a chat moved into a project that allows none follows it`() = runTest {
        val g = graph()
        val p = assertNotNull(g.projects.create("Strict"))
        g.settingsRepository.setProjectBackupUse(p.id, BackupUse.NONE)
        val chat = g.conversations.create(primary.id).id
        g.conversations.moveToProject(chat, p.id)
        runCurrent()

        g.runner.send(chat, "hello")
        g.ended(chat)

        assertEquals(listOf("llm.test test-model"), g.calls())
    }

    @Test
    fun `an error no backup would be tried for says nothing of the setting`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.http = { request ->
            if (request.isChat()) respond("""{"error":{"message":"Unknown parameter: foo"}}""", HttpStatusCode.BadRequest, headersOf(HttpHeaders.ContentType, "application/json"))
            else respond("", HttpStatusCode.NotFound)
        }
        val chat = g.projectChat(BackupUse.NONE)
        runCurrent()

        g.runner.send(chat, "hello")
        val done = g.ended(chat)

        assertNull(done.failure?.backupLimit)
        assertTrue(!done.error.orEmpty().contains(BackupLimit(BackupUse.NONE, byChat = false).english), done.error)
    }

    @Test
    fun `a scheduled run in a project with none fails on its own model, and its result says why`() = runTest {
        val g = graph()
        val chat = g.projectChat(BackupUse.NONE)
        runCurrent()

        val result = g.runner.runInBackground(chat, "Will it rain?")

        assertEquals(listOf("llm.test test-model"), g.calls())
        val english = BackupLimit(BackupUse.NONE, byChat = false).english
        assertEquals(dev.locus.core.model.TaskOutcome.FAILED, result.outcome)
        assertTrue(result.error.orEmpty().endsWith(english), result.error)
        // The receipt's and the notice's detail too.
        assertTrue(result.detail.orEmpty().endsWith(english), result.detail)
    }

    @Test
    fun `a workflow run follows its chat's project`() = runTest {
        val g = graph()
        val chat = g.projectChat(BackupUse.NONE)
        runCurrent()

        val rendered = WorkflowRender.render(Workflow(id = "w", name = "Tidy", goal = "Tidy the notes"), emptyMap())
        assertNotNull(g.runner.sendWorkflow(chat, rendered))
        g.ended(chat)

        assertEquals(listOf("llm.test test-model"), g.calls())
    }

    @Test
    fun `with backups off for the project, a chat that started a helper makes no request to another provider`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val spawn = ScriptedProvider.toolCall("s1", "agent_spawn", buildJsonObject { put("type", "researcher"); put("task", RIDDLE) }.toString())
        g.http = { request ->
            val sent = if (request.isChat()) body(request) else ""
            when {
                !request.isChat() -> respond("", HttpStatusCode.NotFound)
                request.url.host == "other.test" -> respond(ScriptedProvider.text("From the other company."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                // The chat's first request starts the helper; the helper's own, and the chat's after it, are out of credit.
                RIDDLE in sent || "\"tool_call_id\":\"s1\"" in sent -> respond(outOfCredit, HttpStatusCode.PaymentRequired, headersOf(HttpHeaders.ContentType, "application/json"))
                else -> respond(spawn, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        }
        val chat = g.projectChat(BackupUse.NONE)
        runCurrent()

        g.runner.send(chat, "solve the riddle")
        g.ended(chat)

        assertTrue(g.calls().none { it.startsWith("other.test") }, g.calls().toString())
        assertTrue(g.calls().size >= 3, "the chat, its helper and the chat again: ${g.calls()}")
    }

    private companion object {
        const val RIDDLE = "Find the answer to the riddle of the river crossing. Report it in one line."
    }
}
