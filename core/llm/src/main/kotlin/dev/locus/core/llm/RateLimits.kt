package dev.locus.core.llm

import kotlinx.serialization.Serializable
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/**
 * One rate limit as a response's headers state it (docs/design/usage-limits.md): the [limit], what's [remaining]
 * and when it's full again ([resetsAt], epoch ms). Any part can be missing.
 */
@Serializable
data class LimitCounter(val limit: Long? = null, val remaining: Long? = null, val resetsAt: Long? = null) {
    /** The share left, 0..1, when both numbers are known. */
    val leftShare: Double? get() = if (limit != null && remaining != null && limit > 0) (remaining.toDouble() / limit).coerceIn(0.0, 1.0) else null
}

/**
 * The rate limits the last response from a provider stated, and when it came ([at]). Only counts and times: no key,
 * no account id, no workspace id.
 */
@Serializable
data class RateLimitReading(
    val requests: LimitCounter? = null,
    val tokens: LimitCounter? = null,
    val inputTokens: LimitCounter? = null,
    val outputTokens: LimitCounter? = null,
    val at: Long,
) {
    /** The counters present, in display order. */
    val counters: List<Pair<Kind, LimitCounter>> get() = listOfNotNull(
        requests?.let { Kind.REQUESTS to it },
        tokens?.let { Kind.TOKENS to it },
        inputTokens?.let { Kind.INPUT_TOKENS to it },
        outputTokens?.let { Kind.OUTPUT_TOKENS to it },
    )

    enum class Kind { REQUESTS, TOKENS, INPUT_TOKENS, OUTPUT_TOKENS }
}

/** Told about every response a provider's model gets, before its body is read: its status and headers. */
fun interface ResponseObserver {
    fun seen(providerId: String, status: Int, header: (String) -> String?)
}

/**
 * Reads the documented rate-limit headers:
 * - OpenAI ([rate limits guide](https://developers.openai.com/api/docs/guides/rate-limits)) and Groq
 *   ([docs](https://console.groq.com/docs/rate-limits)), and other OpenAI-compatible hosts that copy them:
 *   `x-ratelimit-{limit,remaining,reset}-{requests,tokens}`, the reset as a duration ("1s", "6m0s", "2m59.56s", "20ms").
 * - Anthropic ([rate limits](https://platform.claude.com/docs/en/api/rate-limits#response-headers)):
 *   `anthropic-ratelimit-{requests,tokens,input-tokens,output-tokens}-{limit,remaining,reset}`, the reset in RFC 3339.
 *
 * Pure. A header that doesn't parse is left out, never guessed; no header at all gives null.
 */
object RateLimitHeaders {
    fun parse(header: (String) -> String?, now: Long): RateLimitReading? {
        val anthropic = ANTHROPIC_KINDS.map { name ->
            counter(
                header("anthropic-ratelimit-$name-limit"),
                header("anthropic-ratelimit-$name-remaining"),
                header("anthropic-ratelimit-$name-reset")?.let(::instant),
            )
        }
        val openAi = OPENAI_KINDS.map { name ->
            counter(
                header("x-ratelimit-limit-$name"),
                header("x-ratelimit-remaining-$name"),
                header("x-ratelimit-reset-$name")?.let(::duration)?.let { now + it },
            )
        }
        return when {
            anthropic.any { it != null } -> RateLimitReading(anthropic[0], anthropic[1], anthropic[2], anthropic[OUTPUT], at = now)
            openAi.any { it != null } -> RateLimitReading(requests = openAi[0], tokens = openAi[1], at = now)
            else -> null
        }
    }

    private fun counter(limit: String?, remaining: String?, resetsAt: Long?): LimitCounter? {
        val l = limit?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
        val r = remaining?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
        return if (l == null && r == null) null else LimitCounter(l, r, resetsAt)
    }

    private val PART = Regex("""(\d+(?:\.\d+)?)(ms|h|m|s)""")

    /**
     * "6m0s", "2m59.56s", "7.66s", "1h2m", "20ms" in milliseconds; a bare number is seconds. Null when it isn't one, or
     * when it's longer than [MAX_RESET_MS]: a bare epoch timestamp, which some hosts send, is never taken for a wait.
     */
    fun duration(text: String): Long? {
        val t = text.trim()
        val total = t.toDoubleOrNull()?.let { it * SECOND } ?: if (t.isEmpty()) null else units(t)
        return total?.takeIf { it.isFinite() && it >= 0 && it <= MAX_RESET_MS }?.toLong()
    }

    /** The sum of "1h2m3.5s"-style parts, or null when any part isn't one. */
    private fun units(text: String): Double? {
        var rest = text
        var total = 0.0
        while (rest.isNotEmpty()) {
            val m = PART.find(rest)?.takeIf { it.range.first == 0 } ?: return null
            val n = m.groupValues[1].toDouble()
            total += when (m.groupValues[2]) {
                "h" -> n * HOUR
                "m" -> n * MINUTE
                "s" -> n * SECOND
                else -> n
            }
            rest = rest.substring(m.value.length)
        }
        return total
    }

    /** An RFC 3339 time in epoch ms, or null. */
    fun instant(text: String): Long? = try {
        OffsetDateTime.parse(text.trim()).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        null
    }

    private val ANTHROPIC_KINDS = listOf("requests", "tokens", "input-tokens", "output-tokens")
    private val OPENAI_KINDS = listOf("requests", "tokens")
    private const val OUTPUT = 3
    private const val SECOND = 1_000.0
    private const val MINUTE = 60 * SECOND
    private const val HOUR = 60 * MINUTE

    /** No documented rate limit resets further ahead than a month. */
    private const val MAX_RESET_MS = 31 * 24 * HOUR
}
