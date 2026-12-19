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
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
    fun `a Bedrock key or session token with a line break is never quoted, and never sent`() = withGraph { g ->
        val bedrock = ProviderConfig("b", "Bedrock", ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Bedrock("us-east-1").baseUrl, "anthropic.claude-opus-5-5")
        val key = listOf("ABSKfakeFirstHalfOfTheKey0123", "fakeSecondHalfOfTheKey4567")
        val token = listOf("IQoJfakeSessionFirstHalf0123", "fakeSessionSecondHalf4567")
        // As a key saved before Locus cleaned what's typed would be stored.
        val stored = kotlinx.serialization.json.buildJsonObject {
            put(CloudSecrets.ACCESS_KEY_ID, kotlinx.serialization.json.JsonPrimitive("AKIAFAKEFAKEFAKEFAKE"))
            put(CloudSecrets.SECRET_ACCESS_KEY, kotlinx.serialization.json.JsonPrimitive("fakeSecretAccessKey0123456789"))
            put(CloudSecrets.SESSION_TOKEN, kotlinx.serialization.json.JsonPrimitive(token.joinToString("\n")))
        }.toString()
        for ((secret, parts) in listOf(key.joinToString("\n") to key, stored to token)) {
            g.secrets.put(SecretStore.providerKey("b"), secret)
            val e = runCatching { g.access.chatModel(bedrock).stream(ConnectionTest.request).toList() }.exceptionOrNull()
            assertNotQuoted(e, parts)
        }
        assertTrue(g.requests.isEmpty(), "nothing was sent")
    }

    @Test
    fun `what errors are scrubbed of`() {
        assertEquals(listOf("h"), errorSecretValues(listOf("h"), null))
        assertEquals(listOf("h"), errorSecretValues(listOf("h"), " "))
        assertEquals(listOf("ABSKfakeFirstHalf\nfakeSecondHalf", "ABSKfakeFirstHalf", "fakeSecondHalf"), errorSecretValues(emptyList(), "ABSKfakeFirstHalf\nfakeSecondHalf\n"))
        val aws = CloudSecrets.awsKeys("AKIAFAKEFAKEFAKEFAKE", "fakeSecretAccessKey0123456789")
        assertEquals(listOf("AKIAFAKEFAKEFAKEFAKE", "fakeSecretAccessKey0123456789"), errorSecretValues(emptyList(), aws))
    }
}
