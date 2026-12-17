package dev.locus.core.data.usage

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.net.URI

/** An amount of money in a currency, as an ISO 4217 code ("USD", "CNY"). */
@Serializable
data class Money(val amount: Double, val currency: String)

/** How often a key's spending cap starts again. */
@Serializable
enum class CapPeriod { DAILY, WEEKLY, MONTHLY }

/**
 * A provider's own balance or key limits, as its documented balance endpoint stated them at [asOf]
 * (docs/design/usage-limits.md, "Balances"). Only amounts and dates: never a key label, an account id or an email.
 */
@Serializable
data class ProviderBalance(
    /** What's left to spend: the account's balance (one per currency), or what's left under the key's cap. */
    val left: List<Money> = emptyList(),
    /** The spending cap, when there is one, how often it starts again and when next. */
    val cap: Money? = null,
    /** Whether [cap] is the key's own limit; false for a limit set on the account, a member or a workspace (OpenRouter's budgets). */
    val keyCap: Boolean = true,
    val capPeriod: CapPeriod? = null,
    val capResetsAt: Long? = null,
    /** Spent on this key this month (UTC), as the provider counts it. */
    val spentThisMonth: Money? = null,
    /** The provider says requests will fail for lack of balance. */
    val exhausted: Boolean = false,
    /** Free-model requests used today and the daily ceiling (OpenRouter). */
    val freeRequestsUsed: Int? = null,
    val freeRequestsLimit: Int? = null,
    val asOf: Long,
)

/** Why a balance couldn't be read just now. */
@Serializable
enum class BalanceProblem {
    /** No connection, or the provider couldn't be reached. */
    OFFLINE,

    /** The provider refused the key (401, 403). */
    KEY_REFUSED,

    /** It answered in a form Locus doesn't know: no numbers rather than wrong ones. */
    UNREADABLE,

    /** The provider has no key saved, or its saved keys can't be read now. */
    NO_KEY,

    /** Its address was changed outside Locus: no key goes there until the user checks it. */
    UNCONFIRMED,

    /** Any other failure (a 5xx, a timeout). */
    FAILED,
}

/**
 * The providers whose balance Locus can read with the key the user already gave it, each from its documented
 * endpoint on the provider's own host. OpenAI's and Anthropic's usage and cost APIs need an admin key, so they're not
 * offered: Locus never asks for more than the key it has.
 */
enum class BalanceSource(val url: String, val docs: String) {
    /** `GET /api/v1/key`: the key's cap, what's left of it and its spend. Any key may call it. */
    OPENROUTER("https://openrouter.ai/api/v1/key", "https://openrouter.ai/docs/api/reference/limits"),

    /** `GET /user/balance`: the account's balance per currency, and whether it's enough for API calls. */
    DEEPSEEK("https://api.deepseek.com/user/balance", "https://api-docs.deepseek.com/api/get-user-balance"),

    /** `GET /v1/users/me/balance`: the account's available balance in USD. */
    MOONSHOT("https://api.moonshot.ai/v1/users/me/balance", "https://platform.kimi.ai/docs/api/balance"),
    ;

    companion object {
        /** [provider]'s balance source, by the host it sends requests to; null for any other provider. */
        fun of(provider: ProviderConfig): BalanceSource? {
            val uri = runCatching { URI(provider.baseUrl.trim()) }.getOrNull()
                ?.takeIf { it.scheme.equals("https", ignoreCase = true) && (provider.format == ApiFormat.OPENAI_CHAT || provider.format == ApiFormat.OPENAI_RESPONSES) }
            return when (uri?.host?.lowercase()) {
                "openrouter.ai" -> OPENROUTER
                "api.deepseek.com" -> DEEPSEEK
                "api.moonshot.ai" -> MOONSHOT
                else -> null
            }
        }
    }
}

/**
 * Reads each provider's documented balance answer. Pure: a body in, a [ProviderBalance] out, or null when the
 * answer isn't in the documented shape (shown as unreadable, never guessed).
 */
object BalanceParsers {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parse(source: BalanceSource, body: String, now: Long): ProviderBalance? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        return when (source) {
            BalanceSource.OPENROUTER -> openRouter(root, now)
            BalanceSource.DEEPSEEK -> deepSeek(root, now)
            BalanceSource.MOONSHOT -> moonshot(root, now)
        }
    }

    /**
     * OpenRouter `GET /api/v1/key` → `data`: `limit` (null for no cap), `limit_remaining`, `limit_reset` (daily, weekly,
     * monthly or null), `effective_budget` (the cap that stops requests first: `limit_usd`, `remaining_usd`,
     * `reset_interval`, `resets_at`, and its `scope`: `key_limit` for the key's own), `usage_monthly`, `is_free_tier` and
     * `free_model_daily_requests` (`used`, `limit`; shown only on the free tier, as it's reported for every account).
     * Credits are dollars.
     */
    internal fun openRouter(root: JsonObject, now: Long): ProviderBalance? {
        val data = root["data"] as? JsonObject ?: return null
        val budget = data["effective_budget"] as? JsonObject
        val budgetCap = budget?.number("limit_usd")
        val budgetLeft = budget?.number("remaining_usd")
        val c = if (budgetCap != null && budgetLeft != null) {
            Cap(budgetCap, budgetLeft, period(budget.text("reset_interval")), budget.text("resets_at")?.let(::instant), budget.text("scope").let { it == null || it == "key_limit" })
        } else {
            Cap(data.number("limit"), data.number("limit_remaining"), period(data.text("limit_reset")), null, key = true)
        }
        val cap = c.cap
        val left = c.left
        val freeTier = (data["is_free_tier"] as? JsonPrimitive)?.booleanOrNull == true
        val free = (data["free_model_daily_requests"] as? JsonObject)?.takeIf { freeTier }
        val freeLimit = free?.int("limit")?.takeIf { it > 0 }
        return ProviderBalance(
            left = listOfNotNull(left?.let { Money(it, USD) }.takeIf { cap != null }),
            cap = cap?.let { Money(it, USD) },
            keyCap = c.key,
            capPeriod = c.period.takeIf { cap != null },
            capResetsAt = c.resetsAt.takeIf { cap != null },
            spentThisMonth = data.number("usage_monthly")?.let { Money(it, USD) },
            exhausted = cap != null && left != null && left <= 0.0,
            freeRequestsUsed = free?.int("used")?.takeIf { freeLimit != null },
            freeRequestsLimit = freeLimit,
            asOf = now,
        )
    }

    private data class Cap(val cap: Double?, val left: Double?, val period: CapPeriod?, val resetsAt: Long?, val key: Boolean)

    /**
     * DeepSeek `GET /user/balance`: `is_available`, and `balance_infos` of `currency` (CNY or USD) and `total_balance`
     * (a string: granted plus topped-up).
     */
    internal fun deepSeek(root: JsonObject, now: Long): ProviderBalance? {
        val available = (root["is_available"] as? JsonPrimitive)?.booleanOrNull
        val infos = (root["balance_infos"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it as? JsonObject }
        if (available == null && infos == null) return null
        val left = infos.orEmpty().mapNotNull { info ->
            val currency = info.text("currency")?.uppercase()?.takeIf { CURRENCY.matches(it) } ?: return@mapNotNull null
            info.number("total_balance")?.let { Money(it, currency) }
        }
        return ProviderBalance(left = left, exhausted = available == false, asOf = now)
    }

    /** Moonshot `GET /v1/users/me/balance`: `code` 0 and `data.available_balance` (cash plus vouchers, USD). */
    internal fun moonshot(root: JsonObject, now: Long): ProviderBalance? {
        val code = (root["code"] as? JsonPrimitive)?.intOrNull
        val available = (root["data"] as? JsonObject)?.number("available_balance")?.takeIf { code == null || code == 0 }
        return available?.let { ProviderBalance(left = listOf(Money(it, USD)), exhausted = it <= 0.0, asOf = now) }
    }

    private fun period(text: String?): CapPeriod? = when (text?.lowercase()) {
        "daily" -> CapPeriod.DAILY
        "weekly" -> CapPeriod.WEEKLY
        "monthly" -> CapPeriod.MONTHLY
        else -> null
    }

    private fun instant(text: String): Long? = dev.locus.core.llm.RateLimitHeaders.instant(text)

    /** A number written as a number or a string ("110.00"); null for null, missing or anything else. */
    private fun JsonObject.number(key: String): Double? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }
        ?.let { p -> p.doubleOrNull ?: p.content.trim().toDoubleOrNull() }?.takeIf { it.isFinite() }

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.intOrNull

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content

    private const val USD = "USD"
    private val CURRENCY = Regex("[A-Z]{3}")
}
