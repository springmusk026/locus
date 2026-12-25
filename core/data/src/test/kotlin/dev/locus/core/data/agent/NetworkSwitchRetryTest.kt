package dev.locus.core.data.agent

import dev.locus.core.agent.auth.ChatGptOAuth
import dev.locus.core.agent.auth.ChatGptSession
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A reply streaming when the phone switches networks (Wi-Fi to mobile data) is ended at once and sent
 * again on the new network, instead of hanging on a socket that died silently (docs/design/stream-timeouts.md).
 */
class NetworkSwitchRetryTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    @Test
    fun `a switch mid-stream retries the reply on the new network`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val firstStarted = CompletableDeferred<Unit>()
        var calls = 0
        g.http = { request ->
            if (request.url.host == "llm.test") {
                calls++
                if (calls == 1) {
                    // The first answer starts, then its socket goes quiet for good.
                    val body = ByteChannel()
                    body.writeStringUtf8("data: {\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}\n\n")
                    body.flush()
                    firstStarted.complete(Unit)
                    respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                } else {
                    respond(ScriptedProvider.text("Hello again."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                }
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        g.networkSwitches.available("wifi")
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val runner = g.runner
        runCurrent()

        runner.send(chat, "hi")
        firstStarted.await()
        g.networkSwitches.available("mobile")
        val done = runner.states.first { it[chat]?.running == false && calls == 2 }.getValue(chat)

        assertEquals("Hello again.", g.conversations.history(chat).last().text)
        assertNull(done.error)
        assertTrue(calls == 2)
    }

    @Test
    fun `without a network the chat says it waits, and the reply comes when it's back`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.http = { request ->
            when {
                request.url.host != "llm.test" -> respond("", HttpStatusCode.NotFound)
                !g.networkSwitches.online.value -> throw java.net.UnknownHostException("llm.test")
                else -> respond(ScriptedProvider.text("Hello."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        }
        g.networkSwitches.unavailable()
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val runner = g.runner
        runCurrent()

        runner.send(chat, "hi")
        runner.states.first { it[chat]?.progressNote == RunNote.WaitingForNetwork }
        g.networkSwitches.available("mobile")
        val done = runner.states.first { it[chat]?.running == false }.getValue(chat)

        assertEquals("Hello.", g.conversations.history(chat).last().text)
        assertNull(done.error)
        assertNull(done.progressNote)
    }

    @Test
    fun `a ChatGPT sign-in whose token ran out waits for the network too, and is refreshed when it's back`() = runTest {
        val chatGpt = ScriptedProvider.config.copy(id = "chatgpt", format = ApiFormat.CHATGPT, baseUrl = "https://api.openai.com/v1")
        val g = TestGraph(backgroundScope, settings.copy(providers = listOf(chatGpt), defaultProviderId = chatGpt.id))
        g.secrets.put(
            SecretStore.chatGptSession(chatGpt.id),
            Json.encodeToString(ChatGptSession.serializer(), ChatGptSession("client", "me", accessToken = "at-1", refreshToken = "rt-1", scopes = listOf(ChatGptOAuth.SCOPE_PLAN), expiresAt = 1, savedAt = 0)),
        )
        val sent = mutableListOf<String?>()
        g.http = { request ->
            when {
                !g.networkSwitches.online.value -> throw java.net.UnknownHostException(request.url.host)
                request.url.toString() == ChatGptOAuth.TOKEN_URL ->
                    respond("""{"access_token":"at-2","refresh_token":"rt-2","expires_in":3600}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                request.url.encodedPath.endsWith("/responses") -> {
                    sent += request.headers[HttpHeaders.Authorization]
                    val reply = """{"type":"response.completed","response":{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Hello."}]}]}}"""
                    respond("data: $reply\n\n", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        g.networkSwitches.unavailable()
        val chat = g.conversations.create(chatGpt.id).id
        val runner = g.runner
        runCurrent()

        runner.send(chat, "hi")
        val waiting = runner.states.first { it[chat]?.progressNote == RunNote.WaitingForNetwork || it[chat]?.error != null }.getValue(chat)
        assertNull(waiting.error)
        g.networkSwitches.available("mobile")
        val done = runner.states.first { it[chat]?.running == false }.getValue(chat)

        assertNull(done.error)
        assertEquals("Hello.", g.conversations.history(chat).last().text)
        assertEquals(listOf<String?>("Bearer at-2"), sent)
    }

    @Test
    fun `a server on the phone or the home network doesn't wait for the internet`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        suspend fun online(url: String) = g.access.chatModel(ScriptedProvider.config.copy(baseUrl = url)).online
        assertEquals(g.networkSwitches.online, online("https://api.openai.com/v1"))
        for (url in listOf("http://127.0.0.1:8080/v1", "http://localhost:11434/v1", "http://192.168.1.20:11434/v1", "http://nas.local:1234/v1")) assertNull(online(url), url)
    }
}
