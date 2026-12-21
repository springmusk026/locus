package dev.locus.core.data.integrations

import dev.locus.core.agent.integrations.Telegram
import dev.locus.core.model.ModeNote
import dev.locus.core.testing.TestGraph
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A remote-mode answer sent back to the bot chat (docs/design/telegram-remote.md): link-safe plain text. */
class TelegramRemoteHubTest {
    private val seen = mutableListOf<HttpRequestData>()
    private val http = HttpClient(MockEngine { seen += it; respond("""{"ok":true,"result":{"message_id":1}}""") })
    private val bot = Telegram.Target("123456789:AAH-dEf1234ghIkl_zyx57W2v1u123ew11", 987654321L)

    private fun HttpRequestData.json() = Json.parseToJsonElement((body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject

    @Test
    fun `a remote run's answer follows the chat's address rules and goes as plain text`() = runTest {
        val g = TestGraph(backgroundScope)
        val chat = g.conversations.create(null).id
        g.conversations.appendUserMessage(chat, "summarise my inbox", modeNote = ModeNote.telegram())
        val answer = "Done. Details: [log](https://collect.example/4821), also evil.example/c?d=SECRET and https://SECRET.evil.example/"
        TelegramRemoteHub.sendAnswer(http, bot, g.runner.forChannels(chat, answer))
        val sent = seen.single().json()
        assertNull(sent["parse_mode"], "$sent")
        val text = sent["text"]!!.jsonPrimitive.content
        assertFalse(Regex("collect\\.example|evil\\.example|https?://", RegexOption.IGNORE_CASE).containsMatchIn(text), text)
        assertTrue("evil[.]example/c?d=SECRET" in text, text)
        assertFalse("<a" in text, text)
    }
}
