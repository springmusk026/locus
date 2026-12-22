package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.TokenUsage
import kotlinx.serialization.json.JsonObject

/**
 * Gemini 4's cache writes, which Google bills but doesn't report (#784). From the caching guide,
 * https://aistudio.google.com/docs/caching?generate-content=true#gemini-4-caching-pricing-changes, and the changelog
 * entry of 2026-12-11, https://aistudio.google.com/docs/changelog, both read 2026-12-22:
 *
 * - From 2027-01-12, cache writes on every Gemini 4 model of the Gemini API (gemini-helium included) cost 1.25x the
 *   input price. Gemini 3 and earlier, and Batch, are not affected. Cached reads stay at 0.05x.
 * - The minimum cacheable prompt is 4,096 tokens, and "Gemini 4 always processes at least the last 2,050 tokens of
 *   every request at the standard input rate".
 * - `"cacheControl": {"mode": "OFF"}` at the top level of a `generateContent` body turns writes off for that request
 *   (billed at 1.0x); reads still work. Accepted now, it takes effect on 2027-01-12.
 * - `usageMetadata` has no cache-write count (API reference), and models.dev lists no `cache_write` price for these
 *   models. So the count is estimated here from the prompt size, and the price filled in ([priced]).
 *
 * The pages give the date without a time zone; Locus takes the start of 2027-01-12 in UTC ([BILLED_FROM_MS]).
 * Each request is estimated at the time it is made, by [clock], so one recorded before that keeps 0 writes and its
 * old cost.
 */
class GeminiCacheWrites(private val clock: () -> Long = System::currentTimeMillis) {
    /** When a request made now is made: the time its estimate is taken at. */
    fun now(): Long = clock()

    /**
     * The tokens one request to [model] made at [at] wrote to the cache: 0 before [BILLED_FROM_MS], for a model that
     * isn't Gemini 4, for a prompt under [MIN_CACHEABLE] tokens, or when the request turned writes off and that was
     * accepted ([writesOff]); else the prompt less its cached part and the last [STANDARD_TAIL] tokens.
     */
    fun estimate(model: String, promptTokens: Int, cachedTokens: Int, writesOff: Boolean, at: Long): Int {
        val written = billed(model, at) && !writesOff && promptTokens >= MIN_CACHEABLE
        return if (written) (promptTokens - cachedTokens.coerceAtLeast(0) - STANDARD_TAIL).coerceAtLeast(0) else 0
    }

    /** [usage] of a native Gemini reply with its estimated writes in [TokenUsage.cacheWrite]. */
    fun withEstimate(usage: TokenUsage, model: String, writesOff: Boolean, at: Long): TokenUsage =
        usage.copy(cacheWrite = estimate(model, usage.input, usage.cacheRead, writesOff, at))

    /**
     * [usage] of a Chat Completions reply from [baseUrl], with the estimate when that is Gemini's OpenAI-compatible
     * endpoint (which is sent no `cacheControl`, so one-off requests write too) and the reply's `usage` ([raw]) carries
     * no `prompt_tokens_details.cache_write_tokens`: a count the provider gives wins. Other hosts (OpenRouter
     * included) are left as they are.
     */
    fun forCompatible(usage: TokenUsage, raw: JsonObject, baseUrl: String, model: String, at: Long): TokenUsage {
        val reported = (raw["prompt_tokens_details"] as? JsonObject)?.containsKey("cache_write_tokens") == true
        return if (reported || !onGeminiApi(baseUrl)) usage else withEstimate(usage, model, writesOff = false, at = at)
    }

    companion object {
        /** 2027-01-12T00:00:00Z, when Gemini 4 cache writes start to be billed. */
        const val BILLED_FROM_MS = 1_799_712_000_000L

        /** The smallest prompt Gemini 4 caches. */
        const val MIN_CACHEABLE = 4_096

        /** The last tokens of every request, always billed at the standard input rate. */
        const val STANDARD_TAIL = 2_050

        /** A cache write's price, as a multiple of the input price. */
        const val WRITE_PRICE = 1.25

        /** The Gemini API's host, for both its own format and its OpenAI-compatible endpoint. */
        const val HOST = "generativelanguage.googleapis.com"

        private val GEMINI_4 = Regex("""^gemini-(4(\.\d+)?|helium)(-|$)""")

        /** Whether [model] (an id, with or without `models/`) is a Gemini 4 model. A `vendor/` id (OpenRouter's) isn't. */
        fun isGemini4(model: String?): Boolean = model != null && GEMINI_4.containsMatchIn(model.trim().lowercase().removePrefix("models/"))

        /** Whether [baseUrl] is the Gemini API's own host. */
        fun onGeminiApi(baseUrl: String): Boolean =
            runCatching { java.net.URI(baseUrl.trim()).host?.lowercase() == HOST }.getOrDefault(false)

        /**
         * Whether a stored request's cache writes were estimated rather than reported: a Gemini 4 [model] through the
         * native format, or Chat Completions to the Gemini API ([baseUrl]; when unknown, any Chat Completions row with a
         * bare Gemini 4 id, since OpenRouter's carry a `google/` prefix). A row whose [format] isn't known (a usage log
         * entry) goes by its id alone. For the notes that say so.
         */
        fun estimated(format: ApiFormat?, model: String?, baseUrl: String? = null): Boolean = isGemini4(model) && when (format) {
            ApiFormat.GEMINI, ApiFormat.OPENAI_CHAT, null -> baseUrl.isNullOrBlank() || onGeminiApi(baseUrl)
            else -> false
        }

        /**
         * [model]'s catalogue entry as priced for a request made at [at] to [baseUrl]: for a Gemini 4 model on the
         * Gemini API from [BILLED_FROM_MS] on, a cache write missing from models.dev costs [WRITE_PRICE] times the
         * input price, at every price step. A write price models.dev lists is kept; anything else is unchanged.
         */
        fun priced(model: CatalogModel, baseUrl: String, modelId: String, at: Long): CatalogModel {
            val price = model.price?.takeIf { it.cacheWrite == null } ?: return model
            return if (billed(modelId, at) && onGeminiApi(baseUrl)) model.copy(price = withWritePrice(price)) else model
        }

        /** Whether a request to [model] made at [at] has its cache writes billed: a Gemini 4 model, from [BILLED_FROM_MS]. */
        private fun billed(model: String, at: Long): Boolean = at >= BILLED_FROM_MS && isGemini4(model)

        private fun withWritePrice(p: ModelPrice): ModelPrice = p.copy(
            cacheWrite = p.cacheWrite ?: (p.input * WRITE_PRICE),
            over200k = p.over200k?.let(::withWritePrice),
            tiers = p.tiers.map { it.copy(price = withWritePrice(it.price)) },
        )
    }
}
