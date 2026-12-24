package dev.locus.core.data.acp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Whether an agent refused a prompt for a limit: its plan or free quota used up, a spending limit, or a rate limit
 * (docs/design/usage-limits.md, "Coding agents' limit errors"). The chat's banner then links to Usage & limits.
 *
 * What the agent states wins over its words: ACP's draft -32003 "Quota exceeded" (Claude, Codex), the HTTP status, and
 * the kind in the error's data (Claude's `errorKind`, OpenCode's `errorName`, Codex's `codexErrorInfo`). Agents that
 * state nothing (Kiro, Copilot) are read by phrases that only a limit has: a full context window or disk isn't one.
 */
internal object AgentLimitErrors {
    /** "Quota exceeded" in ACP's draft error codes (agentclientprotocol.com, protocol/v1/draft/error). */
    private const val QUOTA_EXCEEDED = -32003

    /** HTTP statuses some agents use as the code or put in the data (Gemini CLI's 429, Copilot's 402). */
    private val STATUSES = setOf("402", "429")

    /** The data's fields that name the failure or give its HTTP status. */
    private val KIND_FIELDS = setOf("errorKind", "errorName", "codexErrorInfo", "code", "type", "status")

    /** A stated kind without case or punctuation: `rate_limit`, `provider.free-limit`, `usageLimitExceeded`, `insufficient_quota`. */
    private val KIND = Regex("""quota|billingerror|creditlimit|(rate|usage|free|go|budget|spend|chatgpt|workspace)limit""")
    private val PUNCTUATION = Regex("""[^a-z0-9]""")

    private val WORDS = Regex(
        """(?<!disk )(?<!storage )\bquota\b(?! project)|\brate[ -]?limit|too many requests|\bthrottled\b""" +
            """|\b(usage|spend|spending|credit|session|weekly|5-hour|monthly( request)?|daily( request)?) limit\b""" +
            """|\bhit your limit\b|\bout of (extra )?(credits?|usage)\b|\binsufficient (credits?|balance|funds)\b|\bcredit balance is too low\b""",
        RegexOption.IGNORE_CASE,
    )

    fun isLimit(e: AcpException): Boolean =
        e.code == QUOTA_EXCEEDED || e.code.toString() in STATUSES || statesLimit(e.data) || WORDS.containsMatchIn(e.message.orEmpty())

    /** Looks at the kind fields of [data] and of the objects in it (Codex's kind can be an object: `{"kind": {…}}`). */
    private fun statesLimit(data: JsonElement?): Boolean = when (data) {
        is JsonObject -> data.any { (key, value) -> (key in KIND_FIELDS && value is JsonPrimitive && isKind(value)) || statesLimit(value) }
        is JsonArray -> data.any(::statesLimit)
        else -> false
    }

    private fun isKind(value: JsonPrimitive): Boolean =
        value !is JsonNull && (value.content in STATUSES || KIND.containsMatchIn(value.content.lowercase().replace(PUNCTUATION, "")))
}
