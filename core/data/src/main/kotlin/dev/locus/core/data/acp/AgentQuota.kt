package dev.locus.core.data.acp

import dev.locus.core.data.acp.AcpConnection.Companion.arr
import dev.locus.core.data.acp.AcpConnection.Companion.bool
import dev.locus.core.data.acp.AcpConnection.Companion.obj
import dev.locus.core.data.acp.AcpConnection.Companion.str
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.MonthDay

/**
 * One limit of an agent's plan (docs/design/external-agents.md, "Plan quota"): a 5-hour or weekly window,
 * a monthly allowance, credits. [used] is the share used, 0..1, null when the vendor only said whether it's
 * within the limit ([warning], [limited]). [scope] is the vendor's own name for what the window covers when
 * it isn't everything ("Opus", "Gemini Models"); never an account id or an email.
 */
@Serializable
data class QuotaWindow(
    val kind: Kind,
    val scope: String? = null,
    val used: Double? = null,
    /** When the window starts again, epoch milliseconds. */
    val resetsAt: Long? = null,
    /** A window of another length than the named kinds ([Kind.WINDOW]): its length in minutes. */
    val minutes: Int? = null,
    /** Requests or credits used of [limitAmount], when the vendor counts them. */
    val usedAmount: Double? = null,
    val limitAmount: Double? = null,
    val unlimited: Boolean = false,
    /** A credit balance as the vendor wrote it ("12.50"). */
    val balance: String? = null,
    /** Near the limit (Claude's "allowed_warning"). */
    val warning: Boolean = false,
    /** At the limit: the agent won't run on this window until [resetsAt]. */
    val limited: Boolean = false,
) {
    enum class Kind { FIVE_HOUR, WEEKLY, MONTHLY, CREDITS, PREMIUM_REQUESTS, WINDOW, OTHER }

    /** The share used, counting a limit reached as all of it. */
    val usedShare: Double? get() = used ?: if (limited) 1.0 else null

    /** Whether the window has started again since this was read: what it says is no longer true. */
    fun expired(now: Long): Boolean = resetsAt != null && resetsAt <= now

    /** Same window (kind, scope and length): a newer reading replaces it. */
    fun sameAs(other: QuotaWindow) = kind == other.kind && scope == other.scope && minutes == other.minutes
}

/** An agent's plan as last read: its windows, the plan's name when the vendor gave it, and when it was read. */
@Serializable
data class AgentQuota(
    val windows: List<QuotaWindow>,
    val plan: String? = null,
    /** When this was true, epoch milliseconds: the reading's time, or the Codex session file's. */
    val asOf: Long,
    val source: Source,
) {
    enum class Source {
        /** `_claude/rateLimit` on a usage_update, after a turn. */
        CLAUDE_TURN,

        /** `codex app-server` `account/rateLimits/read`. */
        CODEX_APP_SERVER,

        /** The last `token_count` in Codex's newest session file. */
        CODEX_SESSION_FILE,

        /** `copilot --headless` `account.getQuota`. */
        COPILOT,

        /** `kiro-cli chat "/usage"`. */
        KIRO,
    }

    /**
     * The window closest to its limit, the one a row shows: the highest share used among those still current,
     * the earliest reset on a tie; else one near or at its limit; else the first. Null when none is current.
     */
    fun tightest(now: Long): QuotaWindow? {
        val current = windows.filter { !it.expired(now) }
        return current.filter { it.usedShare != null }.sortedWith(compareByDescending<QuotaWindow> { it.usedShare }.thenBy { it.resetsAt ?: Long.MAX_VALUE }).firstOrNull()
            ?: current.firstOrNull { it.warning || it.limited }
            ?: current.firstOrNull()
    }

    /** This quota with [window] in place of the one it replaces (or added), read at [at]. */
    fun with(window: QuotaWindow, at: Long): AgentQuota = copy(windows = windows.filterNot { it.sameAs(window) } + window, asOf = at)
}

/**
 * Reads plan quota from what the vendors' own tools print (docs/design/external-agents.md, "Plan quota"). Pure: each
 * takes text or JSON and returns null for anything it can't read for sure, so a format that changed shows
 * "unavailable" rather than a wrong number. Only the fields listed are taken; account ids and emails are
 * never copied.
 */
// One reader per vendor's tool and the few JSON helpers they share: split up, each vendor's reader would need the
// same private helpers made public, and the tests read them as one set.
@Suppress("TooManyFunctions")
object QuotaParsers {
    /** The key claude-agent-acp puts its SDK's rate_limit_info under in a usage_update's `_meta`. */
    const val CLAUDE_META_KEY = "_claude/rateLimit"

    private const val PERCENT = 100.0
    private const val FIVE_HOURS = 300
    private const val WEEK = 10_080
    private const val MS = 1_000L
    private const val EPOCH_MS_FROM = 100_000_000_000L
    private const val NAME_CHARS = 40
    private const val ISO_DATE_CHARS = 10
    private val EMPTY = JsonObject(emptyMap())

    /** Claude's `rateLimitType`s Locus shows, as a window's kind and scope. */
    private val CLAUDE_TYPES = mapOf(
        "five_hour" to (QuotaWindow.Kind.FIVE_HOUR to null),
        "seven_day" to (QuotaWindow.Kind.WEEKLY to null),
        "seven_day_opus" to (QuotaWindow.Kind.WEEKLY to "Opus"),
        "seven_day_sonnet" to (QuotaWindow.Kind.WEEKLY to "Sonnet"),
    )

    /**
     * Claude: the window one `rate_limit_info` is about (`rateLimitType` five_hour, seven_day, seven_day_opus,
     * seven_day_sonnet), from a usage_update's `_meta`. `utilization` is a share (0..1); a value over 1 is taken as
     * a percentage. "rejected" is the limit reached, "allowed_warning" near it. Null when there's none, or for a
     * type it doesn't know (overage).
     */
    fun claudeRateLimit(meta: JsonObject?): QuotaWindow? {
        val info = meta?.get(CLAUDE_META_KEY).obj() ?: EMPTY
        val (kind, scope) = info["rateLimitType"].str()?.let(CLAUDE_TYPES::get) ?: return null
        val status = info["status"].str()
        val utilization = info["utilization"].num()?.takeIf { it >= 0 }?.let { if (it > 1.0) it / PERCENT else it }
        return QuotaWindow(
            kind = kind,
            scope = scope,
            used = utilization?.coerceIn(0.0, 1.0),
            resetsAt = info["resetsAt"].num()?.let(::epochMs),
            warning = status == "allowed_warning",
            limited = status == "rejected",
        )
    }

    /**
     * Codex `account/rateLimits/read`'s result (camelCase), or a session file's `rate_limits` (snake_case): each
     * limit's primary and secondary windows (300 minutes: 5-hour, 10080: weekly), credits, and the plan.
     * `rateLimitsByLimitId` is read when present (a limit per model), else `rateLimits`.
     */
    fun codexRateLimits(result: JsonObject?, asOf: Long, source: AgentQuota.Source = AgentQuota.Source.CODEX_APP_SERVER): AgentQuota? {
        val limits = codexLimits(result)
        var plan: String? = null
        val windows = limits.flatMap { (id, limit) ->
            plan = plan ?: cleanName(limit.field("planType", "plan_type").str())?.let(::titleCase)
            val scope = cleanName(id ?: limit.field("limitId", "limit_id").str())?.takeUnless { it == "codex" }
            listOfNotNull(codexWindow(limit["primary"].obj(), scope, asOf), codexWindow(limit["secondary"].obj(), scope, asOf), codexCredits(limit["credits"].obj(), scope))
        }.distinct()
        return if (windows.isEmpty()) null else AgentQuota(windows, plan, asOf, source)
    }

    /** Each limit Codex reports, with its id: `rateLimitsByLimitId` when there is one, else `rateLimits`. */
    private fun codexLimits(result: JsonObject?): List<Pair<String?, JsonObject>> {
        val byId = result?.let { it["rateLimitsByLimitId"] ?: it["rate_limits_by_limit_id"] }.obj()?.takeIf { it.isNotEmpty() }
        return byId?.mapNotNull { (id, v) -> v.obj()?.let { id to it } }
            ?: listOfNotNull(result?.let { it["rateLimits"] ?: it["rate_limits"] }.obj()?.let { o -> o.field("limitId", "limit_id").str() to o })
    }

    private fun codexWindow(window: JsonObject?, scope: String?, asOf: Long): QuotaWindow? {
        val o = window ?: EMPTY
        val percent = o.field("usedPercent", "used_percent").num() ?: return null
        val minutes = o.field("windowDurationMins", "window_minutes").num()?.toInt()
        val kind = when (minutes) {
            FIVE_HOURS -> QuotaWindow.Kind.FIVE_HOUR
            WEEK -> QuotaWindow.Kind.WEEKLY
            null -> QuotaWindow.Kind.OTHER
            else -> QuotaWindow.Kind.WINDOW
        }
        val resets = o.field("resetsAt", "resets_at").num()?.let(::epochMs)
            ?: o["resets_in_seconds"].num()?.let { asOf + (it * MS).toLong() }
        val used = (percent / PERCENT).coerceIn(0.0, 1.0)
        return QuotaWindow(kind, scope, used, resets, minutes = minutes.takeIf { kind == QuotaWindow.Kind.WINDOW }, limited = used >= 1.0)
    }

    private fun codexCredits(o: JsonObject?, scope: String?): QuotaWindow? {
        val unlimited = o?.get("unlimited").bool() == true
        val has = o?.field("hasCredits", "has_credits").bool() == true
        val balance = o?.get("balance")?.let { it.str() ?: (it as? JsonPrimitive)?.content }?.takeIf { it.isNotBlank() && it.length <= NAME_CHARS }
        return if (unlimited || has) QuotaWindow(QuotaWindow.Kind.CREDITS, scope, unlimited = unlimited, balance = balance) else null
    }

    /** `codex app-server`'s answer to request [id]: its JSONL output, the line with that id. Its error, when it answered with one. */
    fun codexAnswer(output: String, id: Int): Pair<JsonObject?, String?>? {
        val line = jsonLines(output).firstOrNull { it["id"].num()?.toInt() == id } ?: return null
        return line["result"].obj() to line["error"].obj()?.get("message").str()
    }

    /**
     * The newest Codex session file's last `token_count` event (`payload.rate_limits`). [output] is what Locus's
     * shell printed: `@@mtime <epoch s>` and the line. The reading's time is the event's own `timestamp`, else
     * the file's.
     */
    fun codexSessionFile(output: String): AgentQuota? {
        val mtime = Regex("""@@mtime (\d+)""").find(output)?.groupValues?.get(1)?.toLongOrNull()?.let { it * MS }
        val event = jsonLines(output).lastOrNull { it["payload"].obj()?.get("type").str() == "token_count" }
        val at = event?.get("timestamp").str()?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: mtime
        val limits = event?.get("payload").obj()?.get("rate_limits").obj()
        return if (at == null || limits == null) null else codexRateLimits(kotlinx.serialization.json.buildJsonObject { put("rate_limits", limits) }, at, AgentQuota.Source.CODEX_SESSION_FILE)
    }

    /**
     * Copilot's `account.getQuota` result: each `quotaSnapshots` entry that isn't unlimited (premium requests
     * above all), with requests used of the entitlement and the reset date. All unlimited: one unlimited window.
     */
    fun copilotQuota(result: JsonObject?, asOf: Long): AgentQuota? {
        val snapshots = result?.get("quotaSnapshots").obj()?.takeIf { it.isNotEmpty() } ?: return null
        val windows = snapshots.mapNotNull { (name, v) ->
            val o = v.obj() ?: return@mapNotNull null
            if (o["isUnlimitedEntitlement"].bool() == true) return@mapNotNull null
            val remaining = o["remainingPercentage"].num()
            val limit = o["entitlementRequests"].num()
            val usedRequests = o["usedRequests"].num()
            val used = remaining?.let { 1.0 - it / PERCENT } ?: if (limit != null && limit > 0 && usedRequests != null) usedRequests / limit else return@mapNotNull null
            QuotaWindow(
                kind = if (name == "premium_interactions") QuotaWindow.Kind.PREMIUM_REQUESTS else QuotaWindow.Kind.OTHER,
                scope = cleanName(name).takeUnless { name == "premium_interactions" }?.replace('_', ' '),
                used = used.coerceIn(0.0, 1.0),
                resetsAt = o["resetDate"].str()?.let(::isoMs),
                usedAmount = usedRequests,
                limitAmount = limit?.takeIf { it > 0 },
                limited = used >= 1.0,
            )
        }.sortedBy { it.kind != QuotaWindow.Kind.PREMIUM_REQUESTS }
        val shown = windows.ifEmpty { listOf(QuotaWindow(QuotaWindow.Kind.PREMIUM_REQUESTS, unlimited = true)) }
        return AgentQuota(shown, null, asOf, AgentQuota.Source.COPILOT)
    }

    /** What Copilot's headless server said to request [id] (Content-Length framed JSON-RPC): its result, or its error's message. */
    fun copilotAnswer(output: String, id: Int): Pair<JsonObject?, String?>? {
        val bodies = output.split(FRAME_HEADER).drop(1).mapNotNull { body -> parseObject(body.trim()) }
        val answer = bodies.firstOrNull { it["id"].num()?.toInt() == id } ?: return null
        return answer["result"].obj() to answer["error"].obj()?.get("message").str()
    }

    /** Copilot says this when it can't reach GitHub as well as when signed out; Locus's own check tells them apart. */
    fun copilotNotAuthenticated(message: String?): Boolean = message?.contains("Not authenticated", ignoreCase = true) == true

    private val FRAME_HEADER = Regex("""Content-Length:\s*\d+\r?\n(?:[A-Za-z-]+:[^\r\n]*\r?\n)*\r?\n""")

    /**
     * Kiro's `/usage` text (from `--output-format stream-json`'s `runFinished.data.finalText`, or the plain text):
     *
     * ```
     * Estimated Usage | resets on 2027-01-01 | KIRO FREE
     * Credits (0.36 of 50 covered in plan), 0.7%
     * Kiro first-upgrade welcome credits: 0.00/0 credits used, expires in 357 days
     * ```
     *
     * and the older boxed layout's `███ 12% (resets on 01/31)`. Null unless the credits line is there.
     */
    fun kiroUsage(output: String, asOf: Long): AgentQuota? {
        val text = stripAnsi(kiroFinalText(output) ?: output)
        val resets = Regex("""resets on (\d{4}-\d{2}-\d{2})""").find(text)?.groupValues?.get(1)
            ?.let { runCatching { LocalDate.parse(it).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrNull() }
        val plan = Regex("""(?m)^\s*Estimated Usage\b.*\|\s*([^|\r\n]+?)\s*$""").find(text)?.groupValues?.get(1)
            ?.takeUnless { it.startsWith("resets", ignoreCase = true) }?.let(::cleanName)?.let(::titleCase)
        val credits = Regex("""Credits \(([\d.]+) of ([\d.]+) covered in plan\),\s*([\d.]+)%""").find(text)
        val windows = mutableListOf<QuotaWindow>()
        if (credits != null) {
            val (usedText, limitText, percentText) = credits.destructured
            val usedAmount = usedText.toDoubleOrNull()
            val limit = limitText.toDoubleOrNull()
            val share = percentText.toDoubleOrNull()?.div(PERCENT) ?: if (usedAmount != null && limit != null && limit > 0) usedAmount / limit else null
            if (share != null) windows += QuotaWindow(QuotaWindow.Kind.MONTHLY, null, share.coerceIn(0.0, 1.0), resets, usedAmount = usedAmount, limitAmount = limit, limited = share >= 1.0)
        } else {
            // The older layout: a bar, the percentage and the reset as month/day.
            Regex("""(\d+(?:\.\d+)?)%\s*\(resets on (\d{1,2})/(\d{1,2})\)""").find(text)?.let { m ->
                val share = m.groupValues[1].toDouble() / PERCENT
                val reset = runCatching { nextDate(MonthDay.of(m.groupValues[2].toInt(), m.groupValues[3].toInt()), asOf) }.getOrNull()
                windows += QuotaWindow(QuotaWindow.Kind.MONTHLY, null, share.coerceIn(0.0, 1.0), reset, limited = share >= 1.0)
            }
        }
        if (windows.isEmpty()) return null
        Regex("""(?m)^\s*([^:\r\n]*credits): ([\d.]+)/([\d.]+) credits used""").findAll(text).forEach { m ->
            val used = m.groupValues[2].toDoubleOrNull() ?: return@forEach
            val limit = m.groupValues[3].toDoubleOrNull()?.takeIf { it > 0 } ?: return@forEach
            windows += QuotaWindow(QuotaWindow.Kind.CREDITS, cleanName(m.groupValues[1]), (used / limit).coerceIn(0.0, 1.0), usedAmount = used, limitAmount = limit)
        }
        return AgentQuota(windows, plan, asOf, AgentQuota.Source.KIRO)
    }

    /** `runFinished.data.finalText` in Kiro's stream-json output; null when there's no such event. */
    private fun kiroFinalText(output: String): String? =
        jsonLines(output).lastOrNull { it["type"].str() == "runFinished" }?.get("data").obj()?.get("finalText").str()

    /**
     * Kiro's `_kiro.dev/metadata` `meteringUsage`: the credits a turn used. A number, an object with `value`,
     * or a list of those (credits only). Null when there's none.
     */
    fun kiroMetering(params: JsonObject): Double? {
        val m = params["meteringUsage"] ?: params["data"].obj()?.get("meteringUsage") ?: return null
        fun one(e: JsonElement?): Double? = e.num() ?: e.obj()?.takeIf { o -> o["unit"].str()?.contains("credit", ignoreCase = true) != false }?.get("value").num()
        val values = (m as? kotlinx.serialization.json.JsonArray)?.mapNotNull(::one) ?: listOfNotNull(one(m))
        return values.takeIf { it.isNotEmpty() }?.sum()?.takeIf { it >= 0 }
    }

    /**
     * The credits a Kiro turn used, from a session_info_update's `_meta` when its `kiro.kind` is `turn_completion`: the sum
     * of `promptTurnSummaries[].usage` whose unit is a credit. Kiro CLI 3.x's V3 engine sends this in place of V2's
     * `_kiro.dev/metadata` (kiro.dev/docs/cli/v3/acp-migration; the shape as kiro-cli 3.11 sends it). Null otherwise.
     */
    fun kiroTurnCredits(meta: JsonObject?): Double? {
        val kiro = meta?.get("kiro").obj()?.takeIf { it["kind"].str() == "turn_completion" } ?: return null
        val values = kiro["promptTurnSummaries"].arr().mapNotNull { e ->
            e.obj()?.takeIf { o -> o["unit"].str()?.contains("credit", ignoreCase = true) != false }?.get("usage").num()
        }
        return values.takeIf { it.isNotEmpty() }?.sum()?.takeIf { it >= 0 }
    }

    /** Each line of [output] that is a JSON object. */
    internal fun jsonLines(output: String): List<JsonObject> = output.lineSequence().mapNotNull { parseObject(it.trim()) }.toList()

    private fun parseObject(text: String): JsonObject? =
        if (!text.startsWith("{")) null else runCatching { AcpConnection.JSON.parseToJsonElement(text) as? JsonObject }.getOrNull()

    private fun stripAnsi(text: String) = text.replace(Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]"""), "").replace("\r", "")

    /** A vendor's name for a plan or a window, when it's a plain short name: never an email or an id-like string. */
    internal fun cleanName(text: String?): String? = text?.trim()?.takeIf {
        it.isNotEmpty() && it.length <= NAME_CHARS && '@' !in it && !Regex("""[0-9a-fA-F-]{16,}""").containsMatchIn(it)
    }

    private fun titleCase(text: String) = text.lowercase().split(Regex("""[\s_]+""")).filter { it.isNotEmpty() }.joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }

    private fun JsonObject.field(a: String, b: String): JsonElement? = this[a] ?: this[b]

    /** A number, or a number written as a string. */
    private fun JsonElement?.num(): Double? = (this as? JsonPrimitive)?.let { p -> p.doubleOrNull ?: p.content.toDoubleOrNull() }

    /** Epoch seconds, or milliseconds when it's that large already. */
    private fun epochMs(value: Double): Long = if (value >= EPOCH_MS_FROM) value.toLong() else (value * MS).toLong()

    private fun isoMs(text: String): Long? = runCatching { Instant.parse(text).toEpochMilli() }.getOrNull()
        ?: runCatching { LocalDate.parse(text.take(ISO_DATE_CHARS)).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrNull()

    /**
     * The next [day] at local midnight on or after [now]. A date without a time ("resets on 2027-01-01") is the
     * user's calendar day: as midnight UTC it showed a day early west of UTC.
     */
    private fun nextDate(day: MonthDay, now: Long): Long {
        val today = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate()
        val thisYear = day.atYear(today.year)
        val date = if (thisYear.isBefore(today)) day.atYear(today.year + 1) else thisYear
        return date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }
}
