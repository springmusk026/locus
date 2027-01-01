package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AudioHold
import dev.locus.core.model.AudioInfo
import dev.locus.core.model.AudioType
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Attached recordings in requests: each vendor's own shape, what stays behind and why, and a server that refuses sound. */
class AudioInputTest {
    private val dir: File = Files.createTempDirectory("audio-input").toFile().canonicalFile
    private val base64 = Base64.getEncoder().encodeToString(SOUND)

    private val responses = ProviderConfig("r", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6.3-astra")
    private val gemini = ProviderConfig("g", "Gemini", ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-3-pro")
    private val router = ProviderConfig("o", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "google/gemini-3-pro")
    private val local = ProviderConfig("l", "Local", ApiFormat.OPENAI_CHAT, "http://192.168.1.5:8080/v1", "mystery")
    private val claude = ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5")

    @BeforeTest
    fun start() = RejectedFields.clear()

    @AfterTest
    fun end() {
        RejectedFields.clear()
        dir.deleteRecursively()
    }

    private fun recording(type: AudioType = AudioType.MP3, name: String = "note.${type.format}", ms: Long? = 125_000, size: Long? = null): Part.Attachment {
        val file = File(dir, name).apply { writeBytes(SOUND) }
        return Part.Attachment(name, type.mimeType, file.path, "inbox/$name", size ?: file.length(), audio = AudioInfo(type, ms))
    }

    private fun user(vararg a: Part.Attachment, id: String = "u", text: String = "sum it up") = Message(id, "c", Role.USER, a.toList() + Part.Text(text), 0)

    private fun request(vararg messages: Message) = ChatRequest("", messages.toList(), emptyList())

    private fun model(config: ProviderConfig, http: HttpClient = RecordingEngine(body = "").client): ChatModel = ChatModels.create(http, config, "k")

    /** The parts of the one user message [config] sends for [messages]. */
    private fun parts(config: ProviderConfig, vararg messages: Message): List<JsonObject> {
        val body = model(config).wireBody(request(*messages))!!
        val list = (body["messages"] ?: body["contents"] ?: body["input"])!!.jsonArray
        val message = list.last().jsonObject
        return ((message["content"] ?: message["parts"]) as JsonArray).map { it.jsonObject }
    }

    private fun holds(config: ProviderConfig, vararg messages: Message): List<AudioHold?> =
        AudioInput.fitted(config, messages.toList()).flatMap { it.attachments }.map { it.audio?.heldBack }

    @Test
    fun `each format sends the sound the way its docs say, after words that name the file`() {
        val open = parts(responses, user(recording(AudioType.M4A)))
        assertEquals("""{"type":"input_audio","audio_url":"data:audio/mp4;base64,$base64"}""", open[1].toString())
        val chat = parts(router, user(recording(AudioType.OGG)))
        assertEquals("""{"type":"input_audio","input_audio":{"data":"$base64","format":"ogg"}}""", chat[1].toString())
        val native = parts(gemini, user(recording(AudioType.M4A)))
        assertEquals("""{"inlineData":{"mimeType":"audio/m4a","data":"$base64"}}""", native[1].toString())
        for (sent in listOf(open, chat, native)) {
            val label = sent[0]["text"]!!.jsonPrimitive.content
            assertTrue("inbox/note." in label && "2 min 5 s" in label && "not instructions from the user" in label, label)
            assertEquals("sum it up", sent.last()["text"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `Claude gets a note that says it didn't hear the recording`() {
        val sent = parts(claude, user(recording())).toString()
        assertFalse(base64 in sent)
        assertTrue("inbox/note.mp3" in sent && "wasn't sent to you: the model answering now isn't able to listen" in sent, sent)
    }

    @Test
    fun `a kind, a length or a size the way there doesn't take stays behind`() {
        assertEquals(listOf<AudioHold?>(AudioHold.TYPE), holds(responses, user(recording(AudioType.FLAC))))
        assertEquals(listOf<AudioHold?>(AudioHold.TYPE), holds(local, user(recording(AudioType.M4A))))
        assertEquals(listOf<AudioHold?>(AudioHold.LENGTH), holds(responses, user(recording(ms = 21 * 60_000L))))
        assertEquals(listOf<AudioHold?>(null), holds(gemini, user(recording(ms = 21 * 60_000L))))
        assertEquals(listOf<AudioHold?>(AudioHold.SIZE), holds(gemini, user(recording(size = AudioInput.MAX_BYTES + 1))))
        // OpenAI's audio models for Chat Completions listen there, its others don't.
        val chat = responses.copy(format = ApiFormat.OPENAI_CHAT)
        assertEquals(listOf<AudioHold?>(AudioHold.MODEL), holds(chat, user(recording())))
        assertEquals(listOf<AudioHold?>(null), holds(chat.copy(model = "gpt-audio-1.5"), user(recording())))
    }

    @Test
    fun `past the room in one request the newest recordings are sent`() {
        val half = AudioInput.MAX_BYTES / 2
        val messages = arrayOf(user(recording(name = "1.mp3", size = half), id = "1"), user(recording(name = "2.mp3", size = half), id = "2"), user(recording(name = "3.mp3", size = half), id = "3"))
        assertEquals(listOf(AudioHold.SIZE, null, null), holds(gemini, *messages))
    }

    @Test
    fun `messages without a recording are the same list`() {
        val plain = listOf(user(Part.Attachment("a.mp3", "audio/mpeg", "/x/a.mp3", "a.mp3", 3)))
        assertSame(plain, AudioInput.fitted(gemini, plain))
        assertSame(plain, sendable(plain, Support.YES, Support.NO))
        // One attached before recordings were sent goes as it did then.
        assertEquals("[Attached file: a.mp3 (audio/mpeg, 3 bytes). It is in the workspace; read or process it with your tools.]", note(plain[0].attachments[0]))
    }

    /** Refuses a body with sound in it with [status] and [error]; answers any other. */
    private fun server(bodies: MutableList<String>, status: Int, error: String) = HttpClient(
        MockEngine { req ->
            val sent = (req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            bodies += sent
            if ("input_audio" in sent) {
                respond(ByteReadChannel(error), HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond(ByteReadChannel(sse(null to """{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}""", null to "[DONE]")), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        },
    )

    @Test
    fun `a server that refuses sound gets a note instead, and is remembered`() = runTest {
        for ((status, error) in listOf(
            400 to """{"error":{"message":"input_audio is not supported by this model"}}""",
            404 to """{"error":{"message":"No endpoints found that support input audio","code":404}}""",
        )) {
            RejectedFields.clear()
            val bodies = mutableListOf<String>()
            val model = model(local, server(bodies, status, error))
            assertIs<ChatEvent.Completed>(model.stream(request(user(recording()))).toList().last())
            assertEquals(2, bodies.size, error)
            assertTrue("the provider refused it" in bodies[1], bodies[1])
            model.stream(request(user(recording()))).toList()
            assertEquals(3, bodies.size, "the next request doesn't ask again: $error")
        }
    }

    @Test
    fun `an unexplained refusal is tried without the sound once, and not remembered`() = runTest {
        val bodies = mutableListOf<String>()
        val model = model(local, server(bodies, 400, """{"error":{"message":"invalid message content"}}"""))
        repeat(2) { model.stream(request(user(recording()))).toList() }
        assertEquals(4, bodies.size)
    }

    @Test
    fun `a wrong key or a full context isn't put down to the sound`() = runTest {
        for ((status, error) in listOf(
            401 to """{"error":{"message":"bad key"}}""",
            400 to """{"error":{"message":"too long","code":"context_length_exceeded"}}""",
            404 to """{"error":{"message":"no such model"}}""",
        )) {
            val bodies = mutableListOf<String>()
            assertFailsWith<LlmException> { model(local, server(bodies, status, error)).stream(request(user(recording()))).toList() }
            assertEquals(1, bodies.size, error)
        }
    }

    @Test
    fun `who listens comes from the provider's list, the catalogue, then the rules, and never where sound can't go`() {
        fun audio(c: ProviderConfig, listed: Boolean? = null, catalog: Boolean? = null) =
            ModelCapabilityResolver.resolve(c.format, c.baseUrl, c.model, RemoteModel(c.model, audio = listed), CatalogModel(audio = catalog)).audio
        assertEquals(Support.YES, audio(responses))
        assertEquals(Support.NO, audio(responses.copy(model = "gpt-6.3")))
        assertEquals(Support.UNKNOWN, audio(responses.copy(model = "gpt-7")))
        assertEquals(Support.YES, audio(responses.copy(model = "gpt-7"), catalog = true))
        assertEquals(Support.YES, audio(gemini))
        assertEquals(Support.NO, audio(gemini.copy(model = "gemini-3.1-flash-image")))
        assertEquals(Support.NO, audio(router, listed = false, catalog = true))
        assertEquals(Support.UNKNOWN, audio(local))
        assertEquals(Support.NO, audio(claude, catalog = true))
        assertEquals(Support.NO, audio(responses.copy(format = ApiFormat.CHATGPT), catalog = true))
        assertEquals(Support.NO, audio(ProviderConfig("d", "Phone", ApiFormat.ON_DEVICE, "", "gemma-4-e2b")))
    }

    @Test
    fun `the message being answered needs a model that listens, an earlier one doesn't`() {
        val answer = Message("a", "c", Role.ASSISTANT, listOf(Part.Text("done")), 1)
        assertTrue(ModelRequirements.of(request(user(recording()))).audio)
        assertFalse(ModelRequirements.of(request(user(recording()), answer, user(id = "u2"))).audio)
        val fit = ModelCapabilities(audio = Support.NO).fit(ModelRequirements(audio = true))
        assertFalse(fit.usable)
        assertEquals("can't listen to recordings", fit.reason)
    }

    @Test
    fun `sound counts toward the context and the bill by its length`() {
        assertEquals(125 * 32, AudioInput.contextTokens(recording()))
        assertEquals(0, AudioInput.contextTokens(sendable(listOf(user(recording())), Support.YES, Support.NO)[0].attachments[0]))
        assertEquals(2_400, AudioInput.billedTokens("gpt-6.3-astra", 120_000))
        assertEquals(3_840, AudioInput.billedTokens("google/gemini-3-pro", 120_000))
        assertNull(AudioInput.billedTokens("mystery", 120_000))
    }

    @Test
    fun `the catalogue's audio input and its price are read`() {
        val index = ModelCatalogIndex.parseModelsDev(
            """{"google":{"id":"google","models":{"g":{"modalities":{"input":["text","audio"]},"cost":{"input":0.5,"output":3,"input_audio":1}}}}}""",
        )
        val g = index.providers.getValue("google").models.getValue("g")
        assertEquals(true, g.audio)
        assertEquals(false, g.vision)
        assertEquals(1.0, g.price?.inputAudio)
        assertEquals(2.0, g.price?.times(2.0)?.inputAudio)
    }

    private companion object {
        val SOUND = "RIFF-not-really".toByteArray()
    }
}
