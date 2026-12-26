package dev.locus.core.data.usage

import dev.locus.core.llm.LlmErrorText
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.LlmFailure
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Rate limits seen, limit hits, and balance reads with their states (docs/design/usage-limits.md). */
class ProviderLimitsTest {
    private var now = 1_793_000_000_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun tearDown() = scope.cancel()

    private val openRouter = ProviderConfig("or", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "m")
    private val groq = ProviderConfig("gq", "Groq", ApiFormat.OPENAI_CHAT, "https://api.groq.com/openai/v1", "m")

    private fun limits(store: LimitsStore = LimitsStore(null), fetch: BalanceFetcher) = ProviderLimits(store, fetch, scope) { now }

    private fun <T> await(read: () -> T?): T = runBlocking { withTimeout(5_000) { var v = read(); while (v == null) { delay(10); v = read() }; v } }

    @Test
    fun `rate limits from headers, and a success clears a limit hit`() {
        val l = limits { _, _ -> null }
        l.limitHit("gq", resetsAt = now + 60_000)
        assertEquals(LimitHit(now, now + 60_000), l.hits.value["gq"])
        l.seen("gq", 429) { if (it == "x-ratelimit-remaining-requests") "0" else null }
        assertEquals(0L, l.rateLimits.value["gq"]?.requests?.remaining)
        assertNotNull(l.hits.value["gq"])
        l.seen("gq", 200) { null }
        assertNull(l.hits.value["gq"])
        // Headers without limits leave the last reading.
        assertNotNull(l.rateLimits.value["gq"])
    }

    @Test
    fun `balance read, refused, offline, unreadable and no key`() {
        val answers = ArrayDeque<() -> BalanceAnswer?>(
            listOf(
                { BalanceAnswer(200, """{"data":{"limit":10,"limit_remaining":4,"limit_reset":"monthly"}}""") },
                { throw IOException("no network") },
                { BalanceAnswer(200, "<html/>") },
                { BalanceAnswer(401, "{}") },
                { null },
            ),
        )
        val calls = AtomicInteger()
        val l = limits { p, s ->
            calls.incrementAndGet()
            assertEquals(BalanceSource.OPENROUTER, s)
            assertEquals("or", p.id)
            answers.removeFirst()()
        }
        fun next(force: Boolean = true): BalanceState {
            val before = calls.get()
            l.refreshBalances(listOf(openRouter, groq), force)
            // Each read is a new call; it's done when the state stops checking.
            return await { l.balances.value["or"]?.takeIf { calls.get() > before && !it.checking } }
        }
        val first = next()
        assertEquals(listOf(Money(4.0, "USD")), first.reading?.left)
        assertNull(first.problem)
        // Offline keeps the last reading and says why.
        val offline = next()
        assertEquals(BalanceProblem.OFFLINE, offline.problem)
        assertEquals(first.reading, offline.reading)
        assertEquals(BalanceProblem.UNREADABLE, next().problem)
        // A refused key drops the old reading: it may have been another key's.
        val refused = next()
        assertEquals(BalanceProblem.KEY_REFUSED, refused.problem)
        assertNull(refused.reading)
        assertEquals(BalanceProblem.NO_KEY, next().problem)
        // Groq has no balance endpoint: never asked.
        assertNull(l.balances.value["gq"])
        assertEquals(5, calls.get())
    }

    @Test
    fun `a fresh balance isn't read again unless asked`() {
        val calls = AtomicInteger()
        val l = limits { _, _ -> calls.incrementAndGet(); BalanceAnswer(200, """{"code":0,"data":{"available_balance":2}}""") }
        val moonshot = ProviderConfig("ms", "Moonshot", ApiFormat.OPENAI_CHAT, "https://api.moonshot.ai/v1", "m")
        l.refreshBalances(listOf(moonshot))
        await { l.balances.value["ms"]?.reading }
        l.refreshBalances(listOf(moonshot))
        now += ProviderLimits.STALE_MS - 1
        l.refreshBalances(listOf(moonshot))
        runBlocking { delay(100) }
        assertEquals(1, calls.get())
        now += 1
        l.refreshBalances(listOf(moonshot))
        await { calls.get().takeIf { it == 2 } }
    }

    @Test
    fun `an address changed outside Locus gets no key`() {
        val l = limits { _, _ -> error("must not be asked") }
        l.refreshBalances(listOf(openRouter.copy(addressUnconfirmed = true)), force = true)
        assertEquals(BalanceProblem.UNCONFIRMED, await { l.balances.value["or"]?.takeIf { !it.checking } }.problem)
    }

    @Test
    fun `readings survive a restart, keys never written`() {
        val file = File.createTempFile("usage-limits", ".json").also { it.delete(); it.deleteOnExit() }
        val l = limits(LimitsStore(file)) { _, _ -> BalanceAnswer(200, """{"code":0,"data":{"available_balance":7.5}}""") }
        val moonshot = ProviderConfig("ms", "Moonshot", ApiFormat.OPENAI_CHAT, "https://api.moonshot.ai/v1", "m")
        l.refreshBalances(listOf(moonshot), force = true)
        await { l.balances.value["ms"]?.reading }
        l.seen("ms", 200) { if (it == "x-ratelimit-limit-tokens") "1000" else null }
        // Saving replaces the file: a read at that moment can miss it.
        val saved = await { runCatching { file.readText() }.getOrNull()?.takeIf { "1000" in it && "7.5" in it } }
        assertTrue("Bearer" !in saved)
        val again = limits(LimitsStore(file)) { _, _ -> null }
        assertEquals(listOf(Money(7.5, "USD")), await { again.balances.value["ms"]?.reading }.left)
        assertEquals(1000L, await { again.rateLimits.value["ms"] }.tokens?.limit)
    }

    @Test
    fun `a quota failure is noted with the ChatGPT reset, then goes on`() = runBlocking {
        val hits = mutableListOf<Pair<String, Long?>>()
        val failing = object : dev.locus.core.llm.ChatModel {
            override val format = ApiFormat.CHATGPT
            override fun stream(request: dev.locus.core.llm.ChatRequest) = flow<dev.locus.core.llm.ChatEvent> {
                throw LlmException("limit", 429, kind = LlmFailure.QUOTA, text = LlmErrorText(LlmErrorText.Kind.CHATGPT_LIMIT, resetsAt = 1_793_010_000L))
            }
        }
        val watched = LimitWatchingChatModel(failing, "cg", hit = { id, at -> hits += id to at })
        assertFailsWith<LlmException> { watched.stream(dev.locus.core.llm.ChatRequest("s", emptyList(), emptyList())).toList() }
        assertEquals(listOf<Pair<String, Long?>>("cg" to 1_793_010_000_000L), hits.toList())
        val other = object : dev.locus.core.llm.ChatModel {
            override val format = ApiFormat.OPENAI_CHAT
            override fun stream(request: dev.locus.core.llm.ChatRequest) = flow<dev.locus.core.llm.ChatEvent> { throw LlmException("busy", 429, retryable = true, kind = LlmFailure.RATE_LIMIT) }
        }
        assertFailsWith<LlmException> { LimitWatchingChatModel(other, "gq", hit = { id, at -> hits += id to at }).stream(dev.locus.core.llm.ChatRequest("s", emptyList(), emptyList())).toList() }
        assertEquals(1, hits.size)
        // A quota refusal with only a retry-after: the reset is now plus that wait.
        val waiting = object : dev.locus.core.llm.ChatModel {
            override val format = ApiFormat.OPENAI_CHAT
            override fun stream(request: dev.locus.core.llm.ChatRequest) = flow<dev.locus.core.llm.ChatEvent> { throw LlmException("daily", 429, kind = LlmFailure.QUOTA, retryAfterMs = 60_000) }
        }
        assertFailsWith<LlmException> { LimitWatchingChatModel(waiting, "gm", { id, at -> hits += id to at }) { now }.stream(dev.locus.core.llm.ChatRequest("s", emptyList(), emptyList())).toList() }
        assertEquals("gm" to now + 60_000, hits.last())
    }

    @Test
    fun `a read right after a cold start keeps the saved reading when it fails`() {
        val file = File.createTempFile("usage-limits", ".json").also { it.delete(); it.deleteOnExit() }
        val moonshot = ProviderConfig("ms", "Moonshot", ApiFormat.OPENAI_CHAT, "https://api.moonshot.ai/v1", "m")
        val saved = ProviderBalance(left = listOf(Money(7.5, "USD")), asOf = now - ProviderLimits.STALE_MS)
        LimitsStore(file).save(LimitsFile(hits = mapOf("ms" to LimitHit(now - 1)), balances = mapOf("ms" to saved)))
        val l = limits(LimitsStore(file)) { _, _ -> throw IOException("no network") }
        // Straight away, before the file is read: the read waits for it.
        l.refreshBalances(listOf(moonshot))
        l.seen("ms", 200) { null }
        val state = await { l.balances.value["ms"]?.takeIf { it.problem != null && !it.checking } }
        assertEquals(BalanceProblem.OFFLINE, state.problem)
        assertEquals(saved, state.reading)
        // The success seen before the file was read lifted the saved limit hit.
        assertNull(l.hits.value["ms"])
    }

    @Test
    fun `a failed read is tried again on the next open`() {
        val calls = AtomicInteger()
        val l = limits { _, _ -> calls.incrementAndGet(); throw IOException("no network") }
        val moonshot = ProviderConfig("ms", "Moonshot", ApiFormat.OPENAI_CHAT, "https://api.moonshot.ai/v1", "m")
        l.refreshBalances(listOf(moonshot))
        await { l.balances.value["ms"]?.takeIf { it.problem != null && !it.checking } }
        l.refreshBalances(listOf(moonshot))
        await { calls.get().takeIf { it == 2 } }
    }
}
