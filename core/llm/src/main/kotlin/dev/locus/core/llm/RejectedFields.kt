package dev.locus.core.llm

import dev.locus.core.model.ProviderConfig
import java.util.concurrent.ConcurrentHashMap

/**
 * Optional request fields a provider refused, remembered until the app restarts (#528), as [MidChatEffort] and
 * [SystemPlacement] remember theirs. A server that refuses `stream_options`, a cache hint, the effort field or the
 * reasoning sent back gets the request again without it; without this memory every later request of every chat
 * paid for that refusal first (a failed round trip each time, doubling latency and rate-limit use on a local server).
 *
 * Kept per provider, address and model, so another model on the same server still gets the field. The effort and
 * reasoning settings are kept per level too ([detail]): a model that refuses `xhigh` may take `high`. Nothing is
 * written to disk: a server that is updated to take the field gets it again after a restart.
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

        /** Responses `reasoning` settings, per level. */
        REASONING,

        /** Responses `prompt_cache_key`. */
        CACHE_KEY,
    }

    private val rejected = ConcurrentHashMap.newKeySet<String>()

    /** Whether [config]'s server refused [field] (at [detail], for a per-level field) since the app started. */
    fun refused(config: ProviderConfig, field: Field, detail: String = ""): Boolean = key(config, field, detail) in rejected

    /** Remembers that [config]'s server refused [field] (at [detail]). */
    fun reject(config: ProviderConfig, field: Field, detail: String = "") {
        rejected += key(config, field, detail)
    }

    /** For tests: forget every refusal. */
    fun clear() = rejected.clear()

    private fun key(config: ProviderConfig, field: Field, detail: String) =
        "${config.id}|${config.format}|${config.baseUrl.trim().trimEnd('/')}|${config.model.trim()}|$field|${detail.trim().lowercase()}"
}
