package dev.locus.core.data.auth

import dev.locus.core.data.network.errorSecretValues
import dev.locus.core.datastore.SecretStore
import dev.locus.core.llm.ConnectionTest
import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.CloudSecrets
import dev.locus.core.model.ProviderConfig
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A provider's own saved key never reaches an error the chat shows (#326): not when the server echoes it, and not
 * when a pasted key with a line break in it can't be sent. Fake keys only. On real time (runBlocking), as
 * ConnectionTestAccessTest explains.
 */
class ProviderKeyErrorsTest {
    private fun withGraph(block: suspend (TestGraph) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        try {
            block(TestGraph(scope))
        } finally {
            scope.coroutineContext[Job]?.cancel()
        }
    }

    /** Neither [parts] nor the whole value is in the message or string of [e] or any of its causes. */
    private fun assertNotQuoted(e: Throwable?, parts: List<String>) {
        assertNotNull(e)
        for (t in generateSequence(e) { it.cause }) {
            for (p in parts + parts.joinToString("\n")) {
                assertFalse(p in t.message.orEmpty(), "quoted in ${t::class.simpleName}: ${t.message}")
                assertFalse(p in t.toString(), "quoted in ${t::class.simpleName}: $t")
            }
        }
    }

    @Test
    fun `a key the server echoes in its error is scrubbed, with no extra headers or proxy set`() = withGraph { g ->
        val provider = ProviderConfig("p", "Gateway", ApiFormat.OPENAI_CHAT, "https://gateway.example/v1", "m")
        // No prefix the credential patterns know: only the saved value can catch it.
        val key = "0f1e2d3c4b5a69788796a5b4c3d2e1f0"
        g.secrets.put(SecretStore.providerKey("p"), key)
        g.http = { respond("""{"error":{"message":"The key $key is not valid for this gateway"}}""", HttpStatusCode.BadRequest) }
        val e = runCatching { g.access.chatModel(provider).stream(ConnectionTest.request).toList() }.exceptionOrNull()
        assertNotQuoted(e, listOf(key))
        assertTrue("[secret]" in e?.message.orEmpty(), e?.message)
    }

    @Test
    fun `a saved Bedrock key with a line break is sent on one line, one with an unsendable character never leaves or shows`() = withGraph { g ->
        val bedrock = ProviderConfig("b", "Bedrock", ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Bedrock("us-east-1").baseUrl, "anthropic.claude-opus-5-5")
        // As a key saved before Locus cleaned what's typed would be stored.
        g.secrets.put(SecretStore.providerKey("b"), "ABSKfakeFirstHalfOfTheKey0123\nfakeSecondHalfOfTheKey4567")
        runCatching { g.access.chatModel(bedrock).stream(ConnectionTest.request).toList() }
        assertEquals("Bearer ABSKfakeFirstHalfOfTheKey0123fakeSecondHalfOfTheKey4567", g.requests.single().headers[HttpHeaders.Authorization])

        val token = listOf("IQoJfakeSessionFirstHalf0123", "fakeSessionSecondHalf4567")
        val stored = kotlinx.serialization.json.buildJsonObject {
            put(CloudSecrets.ACCESS_KEY_ID, kotlinx.serialization.json.JsonPrimitive("AKIAFAKEFAKEFAKEFAKE"))
            put(CloudSecrets.SECRET_ACCESS_KEY, kotlinx.serialization.json.JsonPrimitive("fakeSecretAccessKey0123456789"))
            put(CloudSecrets.SESSION_TOKEN, kotlinx.serialization.json.JsonPrimitive(token.joinToString("\u200b")))
        }.toString()
        g.secrets.put(SecretStore.providerKey("b"), stored)
        val e = runCatching { g.access.chatModel(bedrock).stream(ConnectionTest.request).toList() }.exceptionOrNull()
        assertNotQuoted(e, token)
        assertEquals(1, g.requests.size, "nothing more was sent")
    }

    // ---- Placeholder keys and network errors -------------------------------------------------------

    private val local = ProviderConfig("o", "Ollama", ApiFormat.OPENAI_CHAT, "http://ollama:11434/v1", "llama3")

    @Test
    fun `a placeholder key leaves a network error as it was`() = withGraph { g ->
        for ((key, baseUrl) in listOf("ollama" to "http://ollama:11434/v1", "none" to "http://ollama:11434/v1", "my-gateway-host" to "https://My-Gateway-Host.example/v1")) {
            val message = "Failed to connect to ${baseUrl.substringAfter("://").substringBefore('/')}/172.17.0.2:11434 (key $key)"
            g.secrets.put(SecretStore.providerKey("o"), key)
            g.http = { throw java.net.ConnectException(message) }
            val e = runCatching { g.access.chatModel(local.copy(baseUrl = baseUrl)).stream(ConnectionTest.request).toList() }.exceptionOrNull()
            assertIs<java.net.ConnectException>(e, "$key: ${e?.let { it::class.simpleName }}: ${e?.message}")
            assertEquals(message, e.message)
        }
    }

    @Test
    fun `a network error that quotes a real key stays a network error, the key scrubbed`() = withGraph { g ->
        val key = "0f1e2d3c4b5a69788796a5b4c3d2e1f0"
        g.secrets.put(SecretStore.providerKey("o"), key)
        g.http = { throw java.net.ConnectException("Failed to connect with $key to ollama/172.17.0.2:11434") }
        val e = runCatching { g.access.chatModel(local).stream(ConnectionTest.request).toList() }.exceptionOrNull()
        assertIs<java.net.ConnectException>(e)
        assertEquals("Failed to connect with [secret] to ollama/172.17.0.2:11434", e.message)
        assertNotQuoted(e, listOf(key))
    }

    @Test
    fun `a scrubbed provider error keeps what retries and fallback decide on`() = withGraph { g ->
        val key = "0f1e2d3c4b5a69788796a5b4c3d2e1f0"
        g.secrets.put(SecretStore.providerKey("o"), key)
        g.http = { respond("""{"error":{"message":"Overloaded for key $key"}}""", HttpStatusCode.ServiceUnavailable) }
        val e = runCatching { g.access.chatModel(local).stream(ConnectionTest.request).toList() }.exceptionOrNull()
        assertIs<dev.locus.core.llm.LlmException>(e)
        assertNotQuoted(e, listOf(key))
        assertTrue(e.retryable)
        assertEquals(503, e.httpStatus)
    }

    // ---- Backup keys, model lists and key checks ---------------------------------------------------

    @Test
    fun `a backup key the server echoes is scrubbed too`() = withGraph { g ->
        val provider = ProviderConfig("p", "Gateway", ApiFormat.OPENAI_CHAT, "https://gateway.example/v1", "m")
        val backup = "9a8b7c6d5e4f30211203f4e5d6c7b8a9"
        g.settingsRepository.saveProvider(provider, "0f1e2d3c4b5a69788796a5b4c3d2e1f0", backupKeys = backup)
        // The saved key is refused (it rotates to the backup), and the backup's request is echoed back.
        g.http = { r ->
            val auth = r.headers[HttpHeaders.Authorization].orEmpty()
            if (backup in auth) respond("""{"error":{"message":"Bad request from $auth"}}""", HttpStatusCode.BadRequest)
            else respond("""{"error":{"message":"Incorrect API key provided.","code":"invalid_api_key"}}""", HttpStatusCode.Unauthorized)
        }
        val e = runCatching { g.access.chatModel(provider).stream(ConnectionTest.request).toList() }.exceptionOrNull()
        assertTrue(g.requests.any { backup in it.headers[HttpHeaders.Authorization].orEmpty() }, "the backup key was tried")
        assertNotQuoted(e, listOf(backup))
    }

    @Test
    fun `a model list or key check with a key Ktor can't send never shows the key`() = withGraph { g ->
        val provider = ProviderConfig("p", "Gateway", ApiFormat.OPENAI_CHAT, "https://gateway.example/v1", "m")
        val typed = listOf("0f1e2d3c4b5a6978", "8796a5b4c3d2e1f0")
        val typedError = runCatching { g.access.listModels(provider, typed.joinToString("\n")) }.exceptionOrNull()
        assertNotQuoted(typedError, typed)

        val openRouter = ProviderConfig("r", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "m")
        val saved = listOf("9a8b7c6d5e4f3021", "1203f4e5d6c7b8a9")
        for (config in listOf(provider, openRouter)) {
            g.secrets.put(SecretStore.providerKey(config.id), saved.joinToString("\n"))
            assertNotQuoted(runCatching { g.access.checkKey(config) }.exceptionOrNull(), saved)
            assertNotQuoted(runCatching { g.access.listModels(config, null) }.exceptionOrNull(), saved)
        }
        assertTrue(g.requests.isEmpty(), "nothing was sent")
    }

    @Test
    fun `a key stored with a line break and echoed back joined is scrubbed whole`() = withGraph { g ->
        val bedrock = ProviderConfig("b", "Bedrock", ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Bedrock("us-east-1").baseUrl, "anthropic.claude-opus-5-5")
        // The tail is shorter than a piece that counts on its own: only the joined form, as it was sent, catches it.
        g.secrets.put(SecretStore.providerKey("b"), "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\nbc12x")
        g.http = { r -> respond("""{"message":"Invalid ${r.headers[HttpHeaders.Authorization]}"}""", HttpStatusCode.BadRequest) }
        val e = runCatching { g.access.chatModel(bedrock).stream(ConnectionTest.request).toList() }.exceptionOrNull()
        assertEquals("Bearer AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAbc12x", g.requests.single().headers[HttpHeaders.Authorization])
        assertNotNull(e)
        for (t in generateSequence(e) { it.cause }) {
            assertFalse("bc12x" in t.message.orEmpty(), t.message)
            assertFalse("AAAAAAAA" in t.message.orEmpty(), t.message)
        }
        assertTrue("Bearer [secret]" in e.message.orEmpty(), e.message)
    }

    @Test
    fun `what errors are scrubbed of`() {
        assertEquals(listOf("h"), errorSecretValues(listOf("h"), listOf(null), ""))
        assertEquals(listOf("h"), errorSecretValues(listOf("h"), listOf(" "), ""))
        assertEquals(
            listOf("ABSKfakeFirstHalf\nfakeSecondHalf", "ABSKfakeFirstHalffakeSecondHalf", "ABSKfakeFirstHalf", "fakeSecondHalf"),
            errorSecretValues(emptyList(), listOf("ABSKfakeFirstHalf\nfakeSecondHalf\n"), "https://bedrock-mantle.us-east-1.api.aws/anthropic"),
        )
        val aws = CloudSecrets.awsKeys("AKIAFAKEFAKEFAKEFAKE", "fakeSecretAccessKey0123456789")
        assertEquals(listOf("AKIAFAKEFAKEFAKEFAKE", "fakeSecretAccessKey0123456789"), errorSecretValues(emptyList(), listOf(aws), ""))
        // Short keys and pieces, ones in the address (any case) and PEM marker lines are left out; extra headers stay.
        assertEquals(listOf("hdr"), errorSecretValues(listOf("hdr"), listOf("ollama", "1234", "none"), "http://OLLAMA:11434/v1"))
        assertEquals(emptyList(), errorSecretValues(emptyList(), listOf("MyGatewayHost"), "https://mygatewayhost.example/v1"))
        assertEquals(listOf("short ab12cd34ef", "shortab12cd34ef", "ab12cd34ef"), errorSecretValues(emptyList(), listOf("short ab12cd34ef"), ""))
        val pem = "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEF\n-----END PRIVATE KEY-----"
        val needles = errorSecretValues(emptyList(), listOf(pem), "")
        assertTrue("MIIEvQIBADANBgkqhkiG9w0BAQEF" in needles)
        assertTrue(needles.none { it != pem && (it.startsWith("-----") || it.endsWith("-----")) }, needles.toString())
        assertTrue(needles.none { it == "PRIVATE" || it == "KEY-----" })
    }
}
