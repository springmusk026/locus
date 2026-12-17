package dev.locus.core.data.usage

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Each provider's documented balance answer (docs/design/usage-limits.md, "Balances"), and shapes it doesn't document. */
class BalanceParsersTest {
    private val now = 1_793_000_000_000L

    /** openrouter.ai/docs/api/reference/limits: the docs' sample, label shortened. */
    private val openRouterSample = """
        {"data":{"label":"sk-or-v1-...6ed","limit":500,"limit_reset":"weekly","limit_remaining":406.54,"include_byok_in_limit":false,
        "budgets":[],"effective_budget":{"scope":"key_limit","guardrail_id":null,"budget_id":null,"limit_usd":500,"spend_usd":93.46,
        "remaining_usd":406.54,"reset_interval":"weekly","resets_at":"2026-11-23T00:00:00.000Z","include_byok":false},
        "usage":420.01,"usage_daily":93.46,"usage_weekly":93.46,"usage_monthly":420.01,"byok_usage":0,"byok_usage_daily":0,
        "byok_usage_weekly":0,"byok_usage_monthly":0,"is_free_tier":false,"free_model_daily_requests":{"used":1004,"limit":1000,"remaining":0}}}
    """.trimIndent()

    @Test
    fun `OpenRouter's sample`() {
        val b = BalanceParsers.parse(BalanceSource.OPENROUTER, openRouterSample, now)!!
        assertEquals(listOf(Money(406.54, "USD")), b.left)
        assertEquals(Money(500.0, "USD"), b.cap)
        assertEquals(CapPeriod.WEEKLY, b.capPeriod)
        assertEquals(java.time.Instant.parse("2026-11-23T00:00:00Z").toEpochMilli(), b.capResetsAt)
        assertEquals(Money(420.01, "USD"), b.spentThisMonth)
        assertTrue(b.keyCap)
        // Reported for every account, so only shown on the free tier: the sample's account has paid.
        assertNull(b.freeRequestsLimit)
        val free = BalanceParsers.parse(BalanceSource.OPENROUTER, openRouterSample.replace("\"is_free_tier\":false", "\"is_free_tier\":true"), now)!!
        assertEquals(1004, free.freeRequestsUsed)
        assertEquals(1000, free.freeRequestsLimit)
        // A workspace or member budget is a spending limit, not the key's.
        val workspace = BalanceParsers.parse(BalanceSource.OPENROUTER, openRouterSample.replace("\"scope\":\"key_limit\"", "\"scope\":\"workspace\""), now)!!
        assertEquals(false, workspace.keyCap)
        assertFalse(b.exhausted)
        assertEquals(now, b.asOf)
    }

    @Test
    fun `OpenRouter key without a cap shows its spend, no balance`() {
        val b = BalanceParsers.parse(BalanceSource.OPENROUTER, """{"data":{"limit":null,"limit_remaining":null,"limit_reset":null,"effective_budget":null,"usage_monthly":3.5}}""", now)!!
        assertTrue(b.left.isEmpty())
        assertNull(b.cap)
        assertNull(b.capPeriod)
        assertEquals(Money(3.5, "USD"), b.spentThisMonth)
    }

    @Test
    fun `OpenRouter key cap without the newer budget object, spent`() {
        val b = BalanceParsers.parse(BalanceSource.OPENROUTER, """{"data":{"limit":10,"limit_remaining":0,"limit_reset":"daily"}}""", now)!!
        assertEquals(Money(10.0, "USD"), b.cap)
        assertEquals(CapPeriod.DAILY, b.capPeriod)
        assertTrue(b.exhausted)
        assertNull(b.freeRequestsLimit)
    }

    @Test
    fun `DeepSeek's documented shape`() {
        // api-docs.deepseek.com/api/get-user-balance
        val b = BalanceParsers.parse(
            BalanceSource.DEEPSEEK,
            """{"is_available":true,"balance_infos":[{"currency":"CNY","total_balance":"110.00","granted_balance":"10.00","topped_up_balance":"100.00"}]}""",
            now,
        )!!
        assertEquals(listOf(Money(110.0, "CNY")), b.left)
        assertFalse(b.exhausted)
        val empty = BalanceParsers.parse(BalanceSource.DEEPSEEK, """{"is_available":false,"balance_infos":[{"currency":"USD","total_balance":"0.00"},{"currency":"??","total_balance":"1"}]}""", now)!!
        assertTrue(empty.exhausted)
        assertEquals(listOf(Money(0.0, "USD")), empty.left)
    }

    @Test
    fun `Moonshot's sample`() {
        // platform.kimi.ai/docs/api/balance
        val b = BalanceParsers.parse(
            BalanceSource.MOONSHOT,
            """{"code":0,"data":{"available_balance":49.58894,"voucher_balance":46.58893,"cash_balance":3.00001},"scode":"0x0","status":true}""",
            now,
        )!!
        assertEquals(listOf(Money(49.58894, "USD")), b.left)
        assertFalse(b.exhausted)
        assertTrue(BalanceParsers.parse(BalanceSource.MOONSHOT, """{"code":0,"data":{"available_balance":-1.0}}""", now)!!.exhausted)
    }

    @Test
    fun `answers in another shape read as nothing, never a guess`() {
        BalanceSource.entries.forEach { s ->
            assertNull(BalanceParsers.parse(s, "<html>Bad gateway</html>", now), s.name)
            assertNull(BalanceParsers.parse(s, "[]", now), s.name)
            assertNull(BalanceParsers.parse(s, "{}", now), s.name)
        }
        assertNull(BalanceParsers.parse(BalanceSource.MOONSHOT, """{"code":5,"data":{"available_balance":1}}""", now))
    }

    private fun provider(url: String, format: ApiFormat = ApiFormat.OPENAI_CHAT) = ProviderConfig("p", "P", format, url, "m")

    @Test
    fun `sources by the provider's host only`() {
        assertEquals(BalanceSource.OPENROUTER, BalanceSource.of(provider("https://openrouter.ai/api/v1")))
        assertEquals(BalanceSource.DEEPSEEK, BalanceSource.of(provider("https://api.deepseek.com")))
        assertEquals(BalanceSource.DEEPSEEK, BalanceSource.of(provider("https://API.deepseek.com/v1/")))
        assertEquals(BalanceSource.MOONSHOT, BalanceSource.of(provider("https://api.moonshot.ai/v1")))
        // Look-alikes, plain http, other hosts and other formats: nothing asked.
        assertNull(BalanceSource.of(provider("https://openrouter.ai.evil.example/api/v1")))
        assertNull(BalanceSource.of(provider("http://openrouter.ai/api/v1")))
        assertNull(BalanceSource.of(provider("https://api.openai.com/v1")))
        assertNull(BalanceSource.of(provider("https://api.anthropic.com", ApiFormat.ANTHROPIC_MESSAGES)))
        assertNull(BalanceSource.of(provider("https://openrouter.ai/api/v1", ApiFormat.CHATGPT)))
        assertNull(BalanceSource.of(provider("not a url")))
    }
}
