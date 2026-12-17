package dev.locus.core.llm

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The documented rate-limit headers (docs/design/usage-limits.md, "Rate limits"), from each provider's own samples. */
class RateLimitHeadersTest {
    private val now = 1_793_000_000_000L

    private fun of(vararg pairs: Pair<String, String>): (String) -> String? = { name -> pairs.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second }

    @Test
    fun `OpenAI's sample headers`() {
        // developers.openai.com/api/docs/guides/rate-limits
        val r = RateLimitHeaders.parse(
            of(
                "x-ratelimit-limit-requests" to "60", "x-ratelimit-limit-tokens" to "150000",
                "x-ratelimit-remaining-requests" to "59", "x-ratelimit-remaining-tokens" to "149984",
                "x-ratelimit-reset-requests" to "1s", "x-ratelimit-reset-tokens" to "6m0s",
            ),
            now,
        )
        assertEquals(RateLimitReading(requests = LimitCounter(60, 59, now + 1_000), tokens = LimitCounter(150_000, 149_984, now + 360_000), at = now), r)
    }

    @Test
    fun `Groq's fractional resets`() {
        // console.groq.com/docs/rate-limits
        val r = RateLimitHeaders.parse(
            of(
                "x-ratelimit-limit-requests" to "14400", "x-ratelimit-remaining-requests" to "14370", "x-ratelimit-reset-requests" to "2m59.56s",
                "x-ratelimit-limit-tokens" to "18000", "x-ratelimit-remaining-tokens" to "17997", "x-ratelimit-reset-tokens" to "7.66s",
            ),
            now,
        )!!
        assertEquals(now + 179_560, r.requests?.resetsAt)
        assertEquals(now + 7_660, r.tokens?.resetsAt)
        assertEquals(17_997L, r.tokens?.remaining)
    }

    @Test
    fun `Anthropic's headers with RFC 3339 resets`() {
        // platform.claude.com/docs/en/api/rate-limits#response-headers
        val r = RateLimitHeaders.parse(
            of(
                "anthropic-ratelimit-requests-limit" to "4000", "anthropic-ratelimit-requests-remaining" to "3999",
                "anthropic-ratelimit-requests-reset" to "2026-10-26T08:00:05Z",
                "anthropic-ratelimit-input-tokens-limit" to "2000000", "anthropic-ratelimit-input-tokens-remaining" to "1999000",
                "anthropic-ratelimit-input-tokens-reset" to "2026-10-26T08:00:01+00:00",
                "x-ratelimit-limit-requests" to "1",
            ),
            now,
        )!!
        assertEquals(LimitCounter(4_000, 3_999, java.time.Instant.parse("2026-10-26T08:00:05Z").toEpochMilli()), r.requests)
        assertEquals(1_999_000L, r.inputTokens?.remaining)
        assertNull(r.tokens)
        assertNull(r.outputTokens)
        assertEquals(listOf(RateLimitReading.Kind.REQUESTS, RateLimitReading.Kind.INPUT_TOKENS), r.counters.map { it.first })
    }

    @Test
    fun `no headers, or none that parse, give nothing`() {
        assertNull(RateLimitHeaders.parse(of(), now))
        assertNull(RateLimitHeaders.parse(of("x-ratelimit-limit-requests" to "lots", "x-ratelimit-remaining-requests" to "-3"), now))
        // A reset that isn't a duration is left out; the counts still show.
        assertEquals(LimitCounter(10, 9, null), RateLimitHeaders.parse(of("x-ratelimit-limit-requests" to "10", "x-ratelimit-remaining-requests" to "9", "x-ratelimit-reset-requests" to "soon"), now)?.requests)
    }

    @Test
    fun durations() {
        assertEquals(20L, RateLimitHeaders.duration("20ms"))
        assertEquals(3_723_000L, RateLimitHeaders.duration("1h2m3s"))
        assertEquals(56_000L, RateLimitHeaders.duration("56"))
        assertNull(RateLimitHeaders.duration("1x"))
        assertNull(RateLimitHeaders.duration(""))
        assertNull(RateLimitHeaders.duration("-1"))
        // Epoch timestamps (some hosts send them), infinities and overflow are not waits.
        assertNull(RateLimitHeaders.duration("1793000000"))
        assertNull(RateLimitHeaders.duration("1793000000000"))
        assertNull(RateLimitHeaders.duration("Infinity"))
        assertNull(RateLimitHeaders.duration("1e400"))
        assertNull(RateLimitHeaders.duration("99999999h"))
    }

    @Test
    fun `left share`() {
        assertEquals(0.25, LimitCounter(100, 25).leftShare)
        assertNull(LimitCounter(null, 25).leftShare)
        assertNull(LimitCounter(0, 0).leftShare)
    }

    @Test
    fun `each model tells the observer about every response, its headers included`() = runTest {
        val seen = mutableListOf<Pair<String, Int>>()
        var remaining: String? = null
        val observer = ResponseObserver { id, status, header -> seen += id to status; remaining = header("x-ratelimit-remaining-requests") }
        val engine = MockEngine { respond("", HttpStatusCode.TooManyRequests, headersOf("x-ratelimit-remaining-requests", "0")) }
        val http = io.ktor.client.HttpClient(engine)
        val config = ProviderConfig("p1", "Groq", ApiFormat.OPENAI_CHAT, "https://api.groq.com/openai/v1", "m")
        runCatching { ChatModels.create(http, config, "k", observer = observer).stream(ChatRequest("s", listOf(Message("m", "c", Role.USER, listOf(Part.Text("hi")), 0)), emptyList())).toList() }
        assertEquals("p1" to 429, seen.first())
        assertEquals("0", remaining)
    }

    @Test
    fun `an OpenRouter budget refusal is a spending limit with its reset`() {
        // Shape from openrouter.ai/docs/api/reference/errors-and-debugging (403, error.metadata.limit_source).
        val body = """{"error":{"code":403,"message":"Budget exceeded","metadata":{"limit_source":"openrouter_workspace_budget","scope":"member",""" +
            """"limit_usd":10,"spend_usd":10.02,"resets_at":"2026-12-21T00:00:00Z"}}}"""
        val e = httpError("OpenRouter", 403, body)
        assertEquals(LlmFailure.QUOTA, e.kind)
        assertEquals(java.time.Instant.parse("2026-12-21T00:00:00Z").epochSecond, e.text?.resetsAt)
        // A plain 403 is still a key problem.
        assertEquals(LlmFailure.AUTH, httpError("OpenRouter", 403, """{"error":{"code":403,"message":"Forbidden"}}""").kind)
    }
}
