package dev.locus.core.data.agent

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.AudioInfo
import dev.locus.core.model.AudioType
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A recording in a chat whose model is known not to listen stays out of every request the chat leads to, not only its own:
 * a helper that copies the chat and the reflection after the task send the same transcript (docs/design/audio-files.md).
 */
class RecordingOutsideChatTest {
    // Its API takes sound, this model doesn't: only what Locus knows of the model keeps the sound back.
    private val deaf = ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6.3", requiresKey = false)
    private val settings = AppSettings(
        providers = listOf(deaf), defaultProviderId = deaf.id, autoTitle = false, suggestFollowUps = false, reflectAfterTasks = true,
        toolPolicies = mapOf("write_file" to ToolPolicy.ALLOW, "agent_spawn" to ToolPolicy.ALLOW),
    )

    private fun reply(vararg items: String) =
        "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"r\",\"output\":[${items.joinToString()}],\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}}\n\n"

    private fun call(id: String, name: String, args: String) = """{"type":"function_call","call_id":"$id","name":"$name","arguments":${JsonPrimitive(args)}}"""

    private val done = reply("""{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Done."}]}""")

    @Test
    fun `a helper and the reflection get a note for a recording the chat's model can't hear`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val sent = mutableListOf<String>()
        g.http = { request ->
            if (request.url.host == "api.openai.com" && request.url.encodedPath.endsWith("/responses")) {
                val body = request.body.toByteArray().decodeToString()
                synchronized(sent) { sent += body }
                val work = (1..6).map { call("w$it", "write_file", """{"path":"f$it.md","content":"$it"}""") } +
                    call("s1", "agent_spawn", """{"type":"researcher","context":"fork","task":"$TASK"}""")
                respond(if ("function_call_output" in body || HELPER in body) done else reply(*work.toTypedArray()), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val chat = g.conversations.create(deaf.id).id
        g.runner
        runCurrent()
        val file = java.io.File.createTempFile("note", ".mp3").apply { writeText("not really sound"); deleteOnExit() }
        g.runner.send(chat, "sum it up", listOf(Part.Attachment("note.mp3", "audio/mpeg", file.path, "inbox/note.mp3", file.length(), audio = AudioInfo(AudioType.MP3, 60_000))))
        withContext(Dispatchers.Default) { withTimeoutOrNull(LIMIT_MS) { while (synchronized(sent) { sent.none { REFLECTION in it } }) delay(POLL_MS) } }

        val all = synchronized(sent) { sent.toList() }
        assertEquals(1, all.count { HELPER in it }, all.joinToString("\n") { it.takeLast(300) })
        assertEquals(1, all.count { REFLECTION in it }, all.joinToString("\n") { it.takeLast(300) })
        for (body in all) {
            assertFalse("input_audio" in body, body)
            assertTrue("isn't able to listen" in body, body)
        }
    }

    private companion object {
        const val HELPER = "Do just the task below"
        const val REFLECTION = "Automatic reflection"
        const val LIMIT_MS = 20_000L
        const val POLL_MS = 20L
        const val TASK = "Find out what the recording in this chat is about and say so in a sentence."
    }
}
