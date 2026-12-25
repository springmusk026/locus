package dev.locus.core.data.speech

import com.sun.net.httpserver.HttpServer
import dev.locus.core.data.di.NetworkModule
import dev.locus.core.data.network.ProviderHttpClients
import dev.locus.core.data.repository.RetirementNotices
import dev.locus.core.datastore.SecretStore
import dev.locus.core.llm.SpeechException
import dev.locus.core.llm.SpeechProblem
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderNetwork
import dev.locus.core.model.VoiceSettings
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.net.InetSocketAddress
import java.time.Instant
import java.util.Collections
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The user's own voice goes to the provider they chose, with its key, and to nothing else. */
class OwnVoiceSpeechTest {
    private val speech = ProviderConfig("s", "Speech", ApiFormat.OPENAI_CHAT, "https://speech.example/v1", "m")
    private val other = speech.copy(id = "o", name = "Other", baseUrl = "https://other.example/v1")
    private val own = OwnVoice(on = true, providerId = "s", model = "speech-1", voice = "nova")
    private val audio = "ID3 sound".encodeToByteArray()

    private val openAi = speech.copy(id = "s", name = "OpenAI", baseUrl = "https://api.openai.com/v1")
    private val gone = """{"error":{"message":"The model `tts-1` does not exist or you do not have access to it.","code":"model_not_found"}}"""

    private fun at(g: TestGraph, now: String) =
        OwnVoiceSpeech(g.settingsStore, g.access, g.providerClients, g.secrets, RetirementNotices(null) { Instant.parse(now).toEpochMilli() })

    private fun withGraph(vararg providers: ProviderConfig, block: suspend (TestGraph, OwnVoiceSpeech) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val g = TestGraph(scope)
            g.settingsStore.updateData { AppSettings(providers = providers.toList(), defaultProviderId = providers.firstOrNull()?.id, voice = VoiceSettings(own = own)) }
            g.http = { respond(audio) }
            block(g, OwnVoiceSpeech(g.settingsStore, g.access, g.providerClients, g.secrets))
        } finally {
            scope.coroutineContext[Job]?.cancel()
        }
    }

    private suspend fun OwnVoiceSpeech.problem(voice: OwnVoice = own) = assertFailsWith<SpeechException> { audio(voice, "Hello.") }

    @Test
    fun `it asks the chosen provider with that provider's key`() = withGraph(other, speech) { g, s ->
        g.secrets.put(SecretStore.providerKey("s"), "key-of-speech")
        g.secrets.put(SecretStore.providerKey("o"), "key-of-other")
        assertContentEquals(audio, s.audio(own, "Hello."))
        assertEquals("speech.example", g.requests.single().url.host)
        assertEquals("Bearer key-of-speech", g.requests.single().headers[HttpHeaders.Authorization])
    }

    @Test
    fun `nothing is sent without a key, to an unconfirmed address, or when the provider is gone or can't speak`() =
        withGraph(speech, other.copy(addressUnconfirmed = true), speech.copy(id = "a", format = ApiFormat.ANTHROPIC_MESSAGES)) { g, s ->
            assertEquals(SpeechProblem.KEY, s.problem().problem)
            g.secrets.put(SecretStore.providerKey("o"), "key-of-other")
            assertEquals(SpeechProblem.KEY, s.problem(own.copy(providerId = "o")).problem)
            // Never the default provider in its place.
            assertEquals(SpeechProblem.NO_PROVIDER, s.problem(own.copy(providerId = "gone")).problem)
            assertEquals(SpeechProblem.NO_PROVIDER, s.problem(own.copy(providerId = "a")).problem)
            assertTrue(g.requests.isEmpty())
        }

    @Test
    fun `a speech model gone after its day is said to be switched off, and isn't asked for again`() = withGraph(openAi) { g, _ ->
        g.secrets.put(SecretStore.providerKey("s"), "key-of-speech")
        g.http = { respond(gone, HttpStatusCode.NotFound) }
        val voice = own.copy(model = "tts-1")
        assertEquals(SpeechProblem.REFUSED, at(g, "2027-01-05T23:59:59Z").problem(voice).problem)
        val s = at(g, "2027-01-06T00:00:00Z")
        val asked = g.requests.size
        repeat(3) { assertEquals(SpeechProblem.RETIRED, s.problem(voice).problem) }
        assertEquals(asked + 1, g.requests.size)
        assertTrue(s.firstTimeGone(voice))
        assertFalse(s.firstTimeGone(voice))
        assertTrue(s.firstTimeGone(voice.copy(model = "tts-1-hd")))
    }

    @Test
    fun `a speech model that still answers after its day goes on speaking`() = withGraph(openAi) { g, _ ->
        g.secrets.put(SecretStore.providerKey("s"), "key-of-speech")
        assertContentEquals(audio, at(g, "2027-01-07T00:00:00Z").audio(own.copy(model = "tts-1"), "Hello."))
    }

    @Test
    fun `the user's own server without a tts-1 only refused it`() = withGraph(speech) { g, _ ->
        g.secrets.put(SecretStore.providerKey("s"), "key-of-speech")
        g.http = { respond(gone, HttpStatusCode.NotFound) }
        assertEquals(SpeechProblem.REFUSED, at(g, "2027-01-07T00:00:00Z").problem(own.copy(model = "tts-1")).problem)
    }

    @Test
    fun `a key the server echoes isn't in the failure`() = withGraph(speech) { g, s ->
        val key = "0f1e2d3c4b5a69788796a5b4c3d2e1f0"
        g.secrets.put(SecretStore.providerKey("s"), key)
        g.http = { respond("""{"error":{"message":"No voice for $key"}}""", HttpStatusCode.BadRequest) }
        val e = s.problem()
        assertEquals(SpeechProblem.REFUSED, e.problem)
        assertFalse(key in e.detail.orEmpty())
        assertTrue("[secret]" in e.detail.orEmpty(), e.detail)
        assertEquals(null, e.cause)
    }

    @Test
    fun `deleting the voice's provider turns the voice off, another one's leaves it`() = withGraph(speech, other) { g, _ ->
        g.settingsRepository.deleteProvider("o")
        assertEquals(own, g.settingsRepository.current().voice.own)
        g.settingsRepository.deleteProvider("s")
        assertEquals(OwnVoice(), g.settingsRepository.current().voice.own)
    }

    /** With the app's real clients: Ktor over OkHttp, as built for the shared client and for a provider with its own settings. */
    @Test
    fun `the app's own HTTP clients don't follow a redirect with the key`() = withGraph { g, _ ->
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            seen += ex.requestURI.path
            ex.responseHeaders.add("Location", "http://localhost:${server.address.port}/stolen")
            ex.sendResponseHeaders(if (seen.size == 1) 307 else 302, -1)
            ex.close()
        }
        server.start()
        try {
            val ok = NetworkModule.okHttpClient()
            val clients = ProviderHttpClients(NetworkModule.httpClient(ok), ok, g.secrets, g.settingsStore)
            val plain = speech.copy(baseUrl = "http://127.0.0.1:${server.address.port}/v1")
            val headers = plain.copy(id = "h", network = ProviderNetwork(headerNames = listOf("X-Team")))
            g.settingsStore.updateData { it.copy(providers = listOf(plain, headers)) }
            g.secrets.put(SecretStore.providerHeader("h", "X-Team"), "blue")
            for (p in listOf(plain, headers)) {
                g.secrets.put(SecretStore.providerKey(p.id), "key-of-speech")
                assertEquals(SpeechProblem.REFUSED, OwnVoiceSpeech(g.settingsStore, g.access, clients, g.secrets).problem(own.copy(providerId = p.id)).problem)
            }
            assertEquals(listOf("/v1/audio/speech", "/v1/audio/speech"), seen)
        } finally {
            server.stop(0)
        }
    }
}
