package dev.locus.core.data.auth

import dev.locus.core.llm.CheckOutcome
import dev.locus.core.llm.ConnectionProblem
import dev.locus.core.llm.ConnectionTest
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Test connection's credentials and texts (docs/design/test-connection.md): the primary saved key only, nothing shared
 * with chats changed, and every text scrubbed whole before it's shortened. Fake keys only. On real time (runBlocking):
 * the test's own time limit would fire at once on runTest's virtual clock while MockEngine answers.
 */
class ConnectionTestAccessTest {
    private val provider = ProviderConfig("p", "OpenAI", ApiFormat.OPENAI_CHAT, "https://api.openai.test/v1", "gpt")

    private val passing = listOf(
        """{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}""",
        """{"choices":[],"usage":{"prompt_tokens":5,"completion_tokens":1,"total_tokens":6}}""",
        "[DONE]",
    ).joinToString("") { "data: $it\n\n" }

    private fun graph(scope: kotlinx.coroutines.CoroutineScope) = TestGraph(scope)

    @Test
    fun `only the primary key is tried, no key rests in the pool, and a 429 isn't reported as a limit`() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        try {
            val g = graph(scope)
            g.settingsRepository.saveProvider(provider, "fake-primary", backupKeys = "fake-backup-1\nfake-backup-2")
            g.http = { respond("""{"error":{"message":"Incorrect API key provided.","code":"invalid_api_key"}}""", HttpStatusCode.Unauthorized) }
            val refused = assertIs<ConnectionTestResult.Ran>(g.access.testConnection(provider))
            assertEquals(ConnectionProblem.WRONG_KEY, refused.report.checks[0].problem)
            // One request, on the key in the field; never a backup key.
            assertEquals(listOf("Bearer fake-primary"), g.requests.map { it.headers[HttpHeaders.Authorization] })

            g.http = { respond("""{"error":{"message":"Rate limit reached","type":"rate_limit_exceeded"}}""", HttpStatusCode.TooManyRequests, headersOf("retry-after", "30")) }
            val limited = assertIs<ConnectionTestResult.Ran>(g.access.testConnection(provider))
            assertEquals(ConnectionProblem.RATE_LIMITED, limited.report.checks[0].problem)
            assertEquals("Bearer fake-primary", g.requests.last().headers[HttpHeaders.Authorization])
            assertTrue(g.providerLimits.hits.value.isEmpty(), "a test's 429 isn't a limit hit for chats")

            // A chat afterwards still starts on the primary key: the test rested none in the shared pool.
            g.http = { respond(passing, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream")) }
            val before = g.requests.size
            g.access.chatModel(provider).stream(ConnectionTest.request).toList()
            assertEquals("Bearer fake-primary", g.requests[before].headers[HttpHeaders.Authorization])
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun `a saved key echoed across the cut is scrubbed before the detail is shortened`() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        try {
            val g = graph(scope)
            // An Azure-style key: no prefix the credential patterns know, so only the vault's value can catch it.
            val key = "0f1e2d3c4b5a69788796a5b4c3d2e1f0"
            g.settingsRepository.saveProvider(provider, key)
            // The key starts just before the 200-character cut, so shortening first would leave only its prefix.
            val message = "x".repeat(190) + " " + key + " was refused"
            g.http = { respond("""{"error":{"message":"$message"}}""", HttpStatusCode.InternalServerError) }
            val ran = assertIs<ConnectionTestResult.Ran>(g.access.testConnection(provider))
            val detail = ran.report.checks[0].detail!!
            assertEquals(CheckOutcome.FAIL, ran.report.checks[0].outcome)
            assertTrue(key.take(8) !in detail, detail)
            assertTrue(detail.length <= 201, "still shortened: ${detail.length}")
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }
}
