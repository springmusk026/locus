package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A chat deleted while its background helper is still ending (#852): deleting waits for the helper only so long
 * (AgentRunner's FORGET_WAIT_MS), and one that ends later writes nothing for the chat that's gone: no rows, no saved
 * report, no full report file in the workspace.
 */
class DeletedChatHelperTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        toolPolicies = mapOf("agent_spawn" to ToolPolicy.ALLOW),
    )

    private fun body(request: HttpRequestData) = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    private fun MockRequestHandleScope.sse(text: String) = respond(text, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))

    private val spawn = ScriptedProvider.toolCall(
        "s1", "agent_spawn",
        buildJsonObject {
            put("type", "researcher")
            put("task", RIDDLE)
            put("background", true)
        }.toString(),
    )

    /** A long first reply (longer than a report may be, so it would be saved in full), with a call after it. */
    private val longReplyThenCall = "data: {\"choices\":[{\"delta\":{\"content\":${JsonPrimitive("Notes so far. ".repeat(600))}},\"finish_reason\":null}]}\n\n" +
        ScriptedProvider.toolCall("h1", "list_files", "{}")

    @Test
    fun `a helper that ends after its chat was deleted writes nothing for it`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val answer = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        g.http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                val sent = body(request)
                when {
                    // The agent's turn goes on meanwhile (its next request waits until it's stopped).
                    "\"tool_call_id\":\"s1\"" in sent -> awaitCancellation()
                    // The helper's second reply comes once the test holds the store, so storing it waits, stopped or not.
                    "\"tool_call_id\":\"h1\"" in sent -> {
                        asked.complete(Unit)
                        answer.await()
                        sse(ScriptedProvider.text("Done."))
                    }
                    RIDDLE in sent -> sse(longReplyThenCall)
                    else -> sse(spawn)
                }
            }
        }
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val other = g.conversations.create(ScriptedProvider.config.id).id
        g.runner
        runCurrent()
        g.runner.send(chat, "solve the riddle")
        // Its tool runs on the real IO threads.
        withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { while (!asked.isCompleted) delay(10) } }
        runCurrent()
        assertTrue(asked.isCompleted, "the helper is in its second request")
        val helper = g.conversations.helpers(chat).single().id
        // The store is busy (an empty chat being adopted): the helper's reply waits to be stored, which Stop doesn't end.
        val unlock = CompletableDeferred<Unit>()
        backgroundScope.launch { g.conversations.adoptForAgent(other) { unlock.await(); null } }
        runCurrent()
        answer.complete(Unit)
        runCurrent()

        val deleting = async {
            g.runner.forget(chat)
            g.conversations.delete(chat)
        }
        runCurrent()
        assertFalse(deleting.isCompleted, "deleting waits for the helper")
        // Its run's wait, then its helpers'.
        advanceTimeBy(2 * FORGET_WAIT_MS + 1)
        runCurrent()
        assertTrue(deleting.isCompleted, "deleting waited only so long")
        assertEquals(dev.locus.core.model.SubagentStatus.RUNNING, g.subagents.engine.states.value[helper]?.status, "still ending when the rows went")
        // The helper ends now, after its chat's rows went.
        unlock.complete(Unit)
        runCurrent()
        withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { while (g.subagents.engine.activeCount > 0) delay(10) } }
        runCurrent()
        assertEquals(0, g.subagents.engine.activeCount)

        assertTrue(g.database.conversationRows.none { it.id == chat || it.id == helper })
        assertTrue(g.database.messageRows.none { it.conversationId == chat || it.conversationId == helper })
        assertEquals(emptyList<String>(), File(g.context.noBackupFilesDir, "helper-reports").list().orEmpty().toList())
        assertEquals(emptyList<String>(), File(g.workspace.base, "helpers").list().orEmpty().filter { it.endsWith(".md") })
    }

    /** Where a background helper's end is held while its chat is deleted. */
    private enum class Held { BEFORE_ITS_REPORT_IS_SAVED, AFTER_IT_IS_SAVED, NOWHERE }

    /** Runs a background helper to its end, held at [held] while [delete] deletes the chat; then nothing of it may be left. */
    private fun deletedWhile(held: Held, delete: suspend (TestGraph, String) -> Unit) = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.http = { request ->
            val sent = if (request.url.host == "llm.test") body(request) else ""
            when {
                sent.isEmpty() -> respond("", HttpStatusCode.NotFound)
                "\"tool_call_id\":\"s1\"" in sent -> awaitCancellation()
                RIDDLE in sent && "agent_spawn" !in sent.substringAfter(RIDDLE).substringBefore("\"tools\"") -> sse(ScriptedProvider.text("Take the goat first."))
                else -> sse(spawn)
            }
        }
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        g.runner
        runCurrent()
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val real = g.subagents.parent!!
        g.subagents.parent = object : SubagentParent by real {
            override suspend fun keepReport(state: dev.locus.core.agent.tools.SubagentState, report: String): Boolean {
                if (held == Held.BEFORE_ITS_REPORT_IS_SAVED) hold()
                return real.keepReport(state, report).also { if (held != Held.BEFORE_ITS_REPORT_IS_SAVED) hold() }
            }

            private suspend fun hold() {
                reached.complete(Unit)
                if (held != Held.NOWHERE) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
            }
        }
        g.runner.send(chat, "solve the riddle")
        withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { while (!reached.isCompleted) delay(10) } }
        runCurrent()
        assertTrue(reached.isCompleted, "the helper is saving its report")
        val helper = g.conversations.helpers(chat).single().id

        val deleting = async { delete(g, chat) }
        runCurrent()
        advanceTimeBy(3 * FORGET_WAIT_MS)
        runCurrent()
        assertTrue(deleting.isCompleted)
        release.complete(Unit)
        withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { while (g.subagents.engine.activeCount > 0) delay(10) } }
        runCurrent()

        assertEquals(0, g.subagents.engine.activeCount)
        assertTrue(g.database.conversationRows.none { it.id == chat || it.id == helper })
        assertTrue(g.database.messageRows.none { it.conversationId == chat || it.conversationId == helper })
        assertEquals(emptyList<String>(), File(g.context.noBackupFilesDir, "helper-reports").list().orEmpty().toList(), "$held")
    }

    private val byTheUser: suspend (TestGraph, String) -> Unit = { g, chat ->
        g.runner.forget(chat)
        g.conversations.delete(chat)
    }

    /** As retention deletes run chats: the rows first, then what the runner holds, if it says it holds anything. */
    private val byRetention: suspend (TestGraph, String) -> Unit = { g, chat ->
        g.conversations.delete(chat)
        if (g.runner.knows(chat)) g.runner.forget(chat)
    }

    @Test
    fun `deleted before the helper's report is saved`() = deletedWhile(Held.BEFORE_ITS_REPORT_IS_SAVED, byTheUser)

    @Test
    fun `deleted right after the helper's report was saved`() = deletedWhile(Held.AFTER_IT_IS_SAVED, byTheUser)

    @Test
    fun `deleted once the helper has ended, its report waiting for the chat`() = deletedWhile(Held.NOWHERE, byTheUser)

    @Test
    fun `retention deletes the rows before the helper's report is saved`() = deletedWhile(Held.BEFORE_ITS_REPORT_IS_SAVED, byRetention)

    @Test
    fun `retention deletes the rows right after the helper's report was saved`() = deletedWhile(Held.AFTER_IT_IS_SAVED, byRetention)

    @Test
    fun `retention deletes the rows once the helper has ended`() = deletedWhile(Held.NOWHERE, byRetention)

    @Test
    fun `a chat deleted between the store's check and its insert gets no row, and the write fails nothing`() = runTest {
        val g = TestGraph(backgroundScope)
        val chat = g.conversations.create(null).id
        // The delete lands after appendLocus found the chat, before its insert.
        g.database.beforeLeafInsert = {
            g.database.beforeLeafInsert = {}
            g.conversations.delete(chat)
        }

        g.conversations.append(dev.locus.core.model.Message("late", chat, dev.locus.core.model.Role.TOOL, listOf(dev.locus.core.model.Part.ToolResult("c1", "list_files", "x")), 1))

        assertTrue(g.database.conversationRows.none { it.id == chat })
        assertTrue(g.database.messageRows.none { it.id == "late" })
    }

    @Test
    fun `a helper stopped with its chat saves no full report`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val asked = CompletableDeferred<Unit>()
        g.http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                val sent = body(request)
                when {
                    "\"tool_call_id\":\"s1\"" in sent -> awaitCancellation()
                    "\"tool_call_id\":\"h1\"" in sent -> {
                        asked.complete(Unit)
                        awaitCancellation()
                    }
                    RIDDLE in sent -> sse(longReplyThenCall)
                    else -> sse(spawn)
                }
            }
        }
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        g.runner
        runCurrent()
        g.runner.send(chat, "solve the riddle")
        withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { while (!asked.isCompleted) delay(10) } }
        runCurrent()
        assertTrue(asked.isCompleted, "the helper is in its second request")

        g.runner.cancel(chat)
        runCurrent()
        withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { while (g.subagents.engine.activeCount > 0) delay(10) } }
        runCurrent()

        assertEquals(dev.locus.core.model.SubagentStatus.CANCELLED, g.subagents.engine.states.value.values.single().status)
        assertEquals(emptyList<String>(), File(g.workspace.base, "helpers").list().orEmpty().filter { it.endsWith(".md") })
        assertEquals(emptyList<String>(), File(g.context.noBackupFilesDir, "helper-reports").list().orEmpty().toList())
    }

    private companion object {
        /** AgentRunner.FORGET_WAIT_MS. */
        const val FORGET_WAIT_MS = 5_000L

        const val RIDDLE = "Find the answer to the riddle of the river crossing. Report it in one line, with the reasoning that led to it, and nothing else."
    }
}
