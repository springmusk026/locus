package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** OpenAI's speech format on the wire (docs/design/voice-mode.md, "Your own voice"). */
class SpeechClientTest {
    private val provider = ProviderConfig("p", "Speech", ApiFormat.OPENAI_CHAT, "https://speech.example/v1/", "m")
    private val mp3 = "ID3 sound".encodeToByteArray()
    private val sent = mutableListOf<HttpRequestData>()
    private val bodies = mutableListOf<String>()
    private val client = SpeechClient()

    private fun http(answer: suspend MockRequestHandleScope.(Int) -> HttpResponseData) = HttpClient(
        MockEngine { request ->
            sent += request
            bodies += request.body.toByteArray().decodeToString()
            answer(sent.size)
        },
    ) { expectSuccess = false }

    private suspend fun say(http: HttpClient, voice: String = "nova", key: String? = "k-123") =
        client.audio(http, provider, key, "speech-1", voice, "Hello.")

    private suspend fun failure(http: HttpClient): SpeechException =
        SpeechException.of(assertFailsWith<Exception> { say(http) })

    @Test
    fun `it posts model, input, voice and format with the bearer key, and nothing else`() = runTest {
        assertContentEquals(mp3, say(http { respond(mp3) }))
        assertEquals("https://speech.example/v1/audio/speech", sent.single().url.toString())
        assertEquals("Bearer k-123", sent.single().headers[HttpHeaders.Authorization])
        assertEquals("""{"model":"speech-1","input":"Hello.","voice":"nova","response_format":"mp3"}""", bodies.single())
    }

    @Test
    fun `no voice name and no key are left out`() = runTest {
        say(http { respond(mp3) }, voice = " ", key = null)
        assertFalse("voice" in bodies.single())
        assertNull(sent.single().headers[HttpHeaders.Authorization])
    }

    @Test
    fun `a server that takes only wav is asked for wav, and at once the next time`() = runTest {
        val wav = wav(size = 4, data = byteArrayOf(1, 2, 3, 4))
        val http = http { n ->
            if (n == 1) respond("""{"error":{"message":"response_format must be one of [wav]"}}""", HttpStatusCode.BadRequest) else respond(wav)
        }
        assertContentEquals(wav, say(http))
        say(http)
        assertEquals(listOf("mp3", "wav", "wav"), bodies.map { it.substringAfterLast(":\"").removeSuffix("\"}") })
    }

    @Test
    fun `each refusal has its own problem, and only a refused format is asked again`() = runTest {
        suspend fun problem(status: Int, body: String = "{}") = failure(http { respond(body, HttpStatusCode.fromValue(status)) }).problem
        assertEquals(SpeechProblem.KEY, problem(401))
        assertEquals(SpeechProblem.BALANCE, problem(402))
        assertEquals(SpeechProblem.BALANCE, problem(429, """{"error":{"code":"insufficient_quota","message":"no quota"}}"""))
        assertEquals(SpeechProblem.BUSY, problem(429))
        assertEquals(SpeechProblem.BUSY, problem(503))
        assertEquals(SpeechProblem.REFUSED, problem(404))
        assertEquals(SpeechProblem.REFUSED, problem(400, """{"error":{"message":"unknown voice"}}"""))
        assertEquals(7, sent.size)
        assertEquals(SpeechProblem.NETWORK, failure(http { throw IOException("down") }).problem)
    }

    @Test
    fun `an answer that isn't audio, or is empty or too large, is refused`() = runTest {
        for (body in listOf("""{"audio":"SUQz"}""".encodeToByteArray(), "<html>".encodeToByteArray(), ByteArray(0), mp3 + ByteArray(8 * 1024 * 1024))) {
            assertEquals(SpeechProblem.NOT_AUDIO, failure(http { respond(body) }).problem)
        }
    }

    @Test
    fun `a redirect is a failure, never followed with the key or the text`() = runTest {
        val http = http { respond("", HttpStatusCode.TemporaryRedirect, headersOf(HttpHeaders.Location, "https://elsewhere.example/v1/audio/speech")) }
        assertEquals(SpeechProblem.REFUSED, failure(http).problem)
        assertEquals(listOf("speech.example"), sent.map { it.url.host })
    }

    @Test
    fun `a wav written before its length was known gets its sizes`() {
        val data = byteArrayOf(1, 2, 3, 4)
        for (unknown in listOf(0, -1)) assertContentEquals(wav(4, data), SpeechAudio.withSizes(wav(unknown, data)))
        // A right size, a cut-off header and other formats are left as they are.
        val whole = wav(2, data)
        assertContentEquals(whole.copyOf(), SpeechAudio.withSizes(whole))
        val cut = wav(4, data).copyOf(20)
        assertContentEquals(cut.copyOf(), SpeechAudio.withSizes(cut))
        assertContentEquals(mp3.copyOf(), SpeechAudio.withSizes(mp3))
        assertTrue(SpeechAudio.isAudio(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x10)))
    }

    /** A WAV with a 4-byte `fmt ` chunk; [size] is what its `data` header says. */
    private fun wav(size: Int, data: ByteArray): ByteArray {
        fun le(n: Int) = ByteArray(4) { (n ushr (8 * it)).toByte() }
        val riff = if (size == 0 || size == -1) size else 4 + 12 + 8 + data.size
        return "RIFF".encodeToByteArray() + le(riff) + "WAVE".encodeToByteArray() + "fmt ".encodeToByteArray() + le(4) + ByteArray(4) +
            "data".encodeToByteArray() + le(size) + data
    }
}
