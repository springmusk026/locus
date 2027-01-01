package dev.locus.core.llm

import dev.locus.core.model.ProviderConfig
import java.util.concurrent.ConcurrentHashMap

/**
 * Optional request fields a provider refused, remembered for [TTL_MS] (#528). A server that refuses `stream_options`, a cache hint, the effort field or the
 * reasoning sent back gets the request again without it; without this memory every later request of every chat
 * paid for that refusal first (a failed round trip each time, doubling latency and rate-limit use on a local server).
 * Only an error that names the field as refused counts ([FieldRefusal]); and the memory ends after half an hour, so a
 * refusal that was a misreading, or a server updated meanwhile, costs the field (prompt caching, usage) for that long at
 * most, and then one failed round trip again if it really is refused.
 *
 * Kept per provider, address and model, so another model on the same server still gets the field. The effort and
 * reasoning settings are kept per level too ([detail]): a model that refuses `xhigh` may take `high`. Nothing is
 * written to disk.
 */
object RejectedFields {
    enum class Field {
        /** Chat Completions `stream_options.include_usage`. */
        USAGE,

        /** Chat Completions `reasoning_effort` / `reasoning.effort`, per level. */
        EFFORT,

        /** Chat Completions cache hints (`cache_control`, `session_id`, `prompt_cache_key`). */
        CACHE,

        /** Chat Completions reasoning sent back on earlier turns (`reasoning_content`, `reasoning_details`; #527). */
        REASONING_REPLAY,

        /** Responses `reasoning` settings, per level; Gemini's `thinkingConfig` (its level, or `includeThoughts`). */
        REASONING,

        /** Responses `prompt_cache_key`. */
        CACHE_KEY,

        /** Gemini `generationConfig.maxOutputTokens`, refused as over the model's own limit. */
        OUTPUT_LIMIT,

        /** Gemini's top-level `cacheControl` (`{"mode": "OFF"}` on one-off Gemini 4 requests, [GeminiCacheWrites]). */
        CACHE_CONTROL,

        /** A recording's sound, per [dev.locus.core.model.AudioType] ([AudioInput]). */
        AUDIO,

        /** Fast mode ([dev.locus.core.model.FastMode]): Anthropic's `speed`, OpenAI's `service_tier`. */
        FAST,
    }

    /** How long a refusal is remembered. */
    const val TTL_MS = 30 * 60_000L

    /** When each refusal was seen, by [key]. */
    private val rejected = ConcurrentHashMap<String, Long>()

    /** The clock refusals are timed by (elapsed time, so changing the phone's clock doesn't matter); a field for tests. */
    @Volatile
    internal var clock: () -> Long = { System.nanoTime() / 1_000_000L }

    /** Whether [config]'s server refused [field] (at [detail], for a per-level field) in the last [TTL_MS]. */
    fun refused(config: ProviderConfig, field: Field, detail: String = ""): Boolean {
        val key = key(config, field, detail)
        val at = rejected[key] ?: return false
        val fresh = clock() - at < TTL_MS
        if (!fresh) rejected.remove(key, at)
        return fresh
    }

    /** Remembers that [config]'s server refused [field] (at [detail]), from now. */
    fun reject(config: ProviderConfig, field: Field, detail: String = "") {
        rejected[key(config, field, detail)] = clock()
    }

    /** For tests: forget every refusal. */
    fun clear() = rejected.clear()

    private fun key(config: ProviderConfig, field: Field, detail: String) =
        "${config.id}|${config.format}|${config.baseUrl.trim().trimEnd('/')}|${config.model.trim()}|$field|${detail.trim().lowercase()}"
}
