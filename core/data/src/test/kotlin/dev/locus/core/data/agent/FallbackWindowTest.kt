package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModelRef
import dev.locus.core.model.Part
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #765: a run that falls back to a backup partway through compacts by the backup's window ([compactionWindow], #757's
 * rule), and the chat's meter measures against it while the backup serves.
 */
class FallbackWindowTest {
    // The chat's own model on a large window, its backup (another provider's default model) on a small one.
    private val primary = ScriptedProvider.config.copy(contextWindow = 200_000)
    private val backup = ScriptedProvider.config.copy(id = "backup", name = "Backup", model = "backup-model", contextWindow = 16_000)
    private val settings = AppSettings(
        providers = listOf(primary, backup), defaultProviderId = primary.id, fallbackModels = listOf(ModelRef(backup.id, backup.model)),
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private fun ok(body: String) = body to HttpStatusCode.OK

    /** A tool call whose request used [promptTokens]. */
    private fun call(promptTokens: Int) = ScriptedProvider.toolCall("c1", "memory_search", """{"query":"coffee"}""")
        .replace("data: [DONE]", "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":$promptTokens,\"completion_tokens\":5}}\n\ndata: [DONE]")

    private fun TestGraph.models(): List<String> = synchronized(requests) {
        requests.filter { it.url.host == "llm.test" }.map {
            val body = (it.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            Json.parseToJsonElement(body).jsonObject.getValue("model").jsonPrimitive.content
        }
    }

    @Test
    fun `a backup with a smaller window compacts at its own threshold, and the meter measures against it`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val replies = ArrayDeque(
            listOf(
                """{"error":{"message":"bad key"}}""" to HttpStatusCode.Unauthorized,
                // 13,000 tokens: past 80% of the backup's 16,000, far below 80% of the chat model's 200,000.
                ok(call(13_000)),
                ok(ScriptedProvider.text("The user asked about coffee; the memory search found nothing saved about it yet.")),
                ok(ScriptedProvider.text("Nothing saved about coffee.")),
            ),
        )
        var calls = 0
        var duringSummary: RunState? = null
        val chat = g.conversations.create(primary.id).id
        val runner = g.runner
        g.http = { request ->
            if (request.url.host == "llm.test") {
                // The third request is the summary's: the run is on the backup by then.
                if (++calls == 3) duringSummary = runner.states.value[chat]
                val (body, status) = synchronized(replies) { replies.removeFirst() }
                val type = if (status == HttpStatusCode.OK) "text/event-stream" else "application/json"
                respond(body, status, headersOf(HttpHeaders.ContentType, type))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        runCurrent()

        runner.send(chat, "what do you know about my coffee?")
        val done = runner.states.first { it[chat]?.running == false && calls == 4 }.getValue(chat)

        assertNull(done.error)
        assertEquals(listOf("test-model", "backup-model", "backup-model", "backup-model"), g.models())
        assertTrue(g.conversations.history(chat).any { m -> m.parts.any { it is Part.Checkpoint } }, "compacted at the backup's threshold")
        assertEquals("backup-model", g.database.usageEventRows.single { it.source == "compaction" }.model)
        // While the backup served, the meter's window was the backup's.
        val serving = duringSummary
        assertTrue(serving?.running == true && serving.fellBack)
        assertEquals(16_000, serving?.servedWindow)
        // The next run starts on the chat's own model: the backup's window goes with the run.
        assertNull(done.servedWindow)
        assertFalse(done.fellBack)
    }
}
