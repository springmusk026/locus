package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.Role
import dev.locus.core.model.SubagentStatus
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Helpers in a chat that also runs with nobody there (a follow-up's run, docs/design/scheduled-runs.md, "Follow-ups"). */
class UnattendedHelpersTest {
    private val provider = ScriptedProvider.config.copy(baseUrl = "https://api.openai.com/v1", model = "gpt-6-sol", fast = true)

    private fun settings(reportsContinue: Boolean) = AppSettings(
        providers = listOf(provider), defaultProviderId = provider.id, autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        toolPolicies = mapOf("agent_spawn" to ToolPolicy.ALLOW), subagentReportsContinue = reportsContinue,
    )

    /** A chat whose agent starts a background helper when the user writes [ASK] and another when a run is to do [CHECK]. */
    private inner class Fixture(test: TestScope, reportsContinue: Boolean = true) {
        val g = TestGraph(test.backgroundScope, settings(reportsContinue))
        val sent = mutableListOf<String>()

        /** Lets the user's helper answer. */
        val userHelper = CompletableDeferred<Unit>()

        init {
            g.http = { request ->
                if (!request.url.encodedPath.endsWith("/chat/completions")) {
                    respond("", HttpStatusCode.NotFound)
                } else {
                    val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    synchronized(sent) { sent += body }
                    respond(answer(body), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                }
            }
        }

        private suspend fun answer(body: String): String = when {
            "[sub-agent report]" in body -> ScriptedProvider.text("The answer is 42.")
            "\"tool_call_id\":\"b1\"" in body -> ScriptedProvider.text("Still on its way.")
            CHECK in body -> spawn("b1", CHECK_TASK)
            CHECK_TASK in body -> ScriptedProvider.text("Finding: 7.")
            "\"tool_call_id\":\"u1\"" in body -> ScriptedProvider.text("A helper is on it.")
            ASK in body -> spawn("u1", USER_TASK)
            else -> userHelper.await().let { ScriptedProvider.text("Finding: 42.") }
        }

        private fun spawn(id: String, task: String) =
            ScriptedProvider.toolCall(id, "agent_spawn", """{"type":"researcher","task":"$task","background":true}""")

        suspend fun reports(chat: String) = g.conversations.history(chat).filter { it.role == Role.USER && "[sub-agent report]" in it.text }
    }

    @Test
    fun `while the user's helper works the chat is busy, and its report still arrives`() = runTest {
        val f = Fixture(this)
        val chat = f.g.conversations.create(provider.id).id
        val runner = f.g.runner
        runCurrent()
        runner.send(chat, ASK)
        runCurrent()
        assertEquals(1, f.g.subagents.engine.activeFor(chat))

        assertTrue(runner.runInBackground(chat, "", results = listOf(CHECK)).busy)
        assertEquals(1, f.g.subagents.engine.activeFor(chat), "its helper works on")
        f.userHelper.complete(Unit)
        runCurrent()
        assertEquals(SubagentStatus.COMPLETED, f.g.conversations.get(f.g.conversations.helpers(chat).single().id)?.agentStatus)
        assertTrue("Finding: 42." in f.reports(chat).single().text)
    }

    @Test
    fun `a report that waited before the run is handed over after it, the run's own isn't`() = runTest {
        val f = Fixture(this, reportsContinue = false)
        f.userHelper.complete(Unit)
        val chat = f.g.conversations.create(provider.id).id
        val runner = f.g.runner
        runCurrent()
        runner.send(chat, ASK)
        runCurrent()
        assertTrue(f.g.subagents.engine.hasUncollected(chat))
        // The run starts in a later millisecond than the report.
        val reported = System.currentTimeMillis()
        while (System.currentTimeMillis() == reported) Thread.onSpinWait()

        f.g.settingsRepository.setSubagentReportsContinue(true)
        val run = async { runner.runInBackground(chat, "", results = listOf(CHECK)) }
        runCurrent()
        assertNull(run.await().error)
        runCurrent()
        assertEquals(2, f.g.conversations.helpers(chat).size)
        val report = f.reports(chat).single().text
        assertTrue("Finding: 42." in report && "Finding: 7." !in report, report)
        assertFalse(f.g.subagents.engine.hasUncollected(chat))
    }

    @Test
    fun `helpers of a run nobody waits for don't use fast mode either`() = runTest {
        val f = Fixture(this)
        f.userHelper.complete(Unit)
        val chat = f.g.conversations.create(provider.id).id
        val runner = f.g.runner
        runCurrent()
        runner.send(chat, ASK)
        runCurrent()
        assertTrue(f.sent.any { USER_TASK in it && ASK !in it }, "the helper ran")
        assertTrue(f.sent.all { FAST in it }, "with the user there, both are fast")

        f.sent.clear()
        val other = f.g.conversations.create(provider.id).id
        val run = async { runner.runInBackground(other, "", results = listOf(CHECK)) }
        runCurrent()
        run.await()
        assertTrue(f.sent.any { CHECK_TASK in it && CHECK !in it }, "the helper ran")
        assertEquals(emptyList(), f.sent.filter { FAST in it })
    }

    private companion object {
        const val ASK = "solve the riddle"
        const val CHECK = "Look again at the parcel."
        const val USER_TASK = "Find the answer to the question of the river crossing. Report it in one line, with the reasoning that led to it, and nothing else."
        const val CHECK_TASK = "Find out where the box from Lisbon is by now. Report it in one line, with where you read it, and nothing else at all."
        const val FAST = "\"service_tier\":\"fast\""
    }
}
