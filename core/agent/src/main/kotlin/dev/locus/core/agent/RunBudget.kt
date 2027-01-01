package dev.locus.core.agent

import dev.locus.core.model.ChargedPart
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.RequestCost
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.TokenUsage

/** Which of a [TaskBudget]'s limits a task reached. */
enum class BudgetLimit { TOKENS, COST, TIME }

/** A task's spend so far against its limits, for the chat ("38k / 200k") and the pause notice. */
data class BudgetMeter(
    val tokens: Long,
    /** The current token allowance (the budget, plus an increment per Continue); null when there's no token limit. */
    val tokenLimit: Long?,
    /** Cost so far; null when the chat model's prices are unknown, unless the provider said what every request was charged. */
    val costUsd: Double?,
    val costLimit: Double?,
    val elapsedMs: Long,
    val timeLimitMs: Long?,
    /** Why a cost limit set for this task doesn't apply, or null. */
    val costUnavailable: String? = null,
    /** Some requests (a helper on another model), or a part of one ([RequestCost.atLeast]), had no price, so the cost is a lower bound. */
    val costPartial: Boolean = false,
    /**
     * Some requests' cache writes, and so their cost, are Locus's estimate from the prompt size (Gemini 4, which
     * doesn't report them: [dev.locus.core.llm.GeminiCacheWrites]).
     */
    val writesEstimated: Boolean = false,
    /**
     * The part of [tokens] that is Locus's estimate, because the provider didn't report it (#858): replies that came
     * without usage, and what failed attempts streamed beyond their last report. 0 when every figure was reported.
     */
    val estimatedTokens: Long = 0,
    /** Some requests were priced at other rates than they ran at ([RequestCost.rough]). */
    val costRough: Boolean = false,
    /** How much of [costUsd] is what the provider said it charged rather than an estimate. */
    val costCharged: ChargedPart = ChargedPart.NONE,
)

/**
 * Accounting for one task: one user message's turn, including the helpers it starts, which share
 * this object through [ToolCallContext.budget]. Every model request of the task is [record]ed by the
 * [AgentLoop] that made it; [exceeded] is checked only between steps, so a task never stops in the
 * middle of a tool call.
 *
 * Tokens count as [TaskBudget.budgetTokens] (cache reads at a tenth). Cost is what the provider said it charged, else estimated from [price],
 * and the cost limit applies only when [costKnown] (the chat model's prices are known). Time is wall
 * clock since the task started, minus the time spent [waitingForUser]. Thread-safe: helpers record
 * from their own coroutines.
 */
class RunBudget(
    val budget: TaskBudget,
    /** Prices of the model a request went to (provider id, model id, when it was sent), or null when unknown. */
    private val price: (providerId: String?, model: String?, at: Long) -> ModelPrice? = { _, _, _ -> null },
    /** Whether the cost limit can apply: the chat model's prices are known. */
    val costKnown: Boolean = false,
    /** Shown when a cost limit is set but [costKnown] is false. */
    val costUnavailable: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Called after every change (a request recorded, Continue, a wait for the user ending). */
    private val onChange: (RunBudget) -> Unit = {},
    /** Whether a request to (provider id, model id) has estimated cache writes ([BudgetMeter.writesEstimated]). */
    private val estimatedWrites: (providerId: String?, model: String?) -> Boolean = { _, _ -> false },
) {
    private val lock = Any()
    private val startedAt = clock()
    private var tokens = 0L
    private var estimatedTokens = 0L
    private var cost = 0.0
    private var costPartial = false
    private var costRough = false
    private var requests = 0
    private var chargedRequests = 0
    private var writesEstimated = false
    private var extraTokens = 0L
    private var extraCost = 0.0
    private var extraMs = 0L
    private var waits = 0
    private var waitStartedAt = 0L
    private var waitedMs = 0L

    /** Whether any limit is set; with none, the task runs exactly as without a budget. */
    val active: Boolean get() = !budget.isOff

    /** The cost limit, when it applies. */
    private val costLimit: Double? get() = budget.costUsd?.takeIf { costKnown }

    /**
     * Adds one model request of this task (the chat's own, or a helper's). [reported] is the part of [usage] the
     * provider reported: all of it by default, null when [usage] is wholly Locus's estimate (a reply without usage,
     * #858). The rest counts toward the limits like any other tokens and shows as [BudgetMeter.estimatedTokens].
     * It's priced at the time it was sent, [totalMs] ago when that's known, as its receipt will be ([RequestCost.sentAt]).
     */
    fun record(usage: TokenUsage?, providerId: String?, model: String?, reported: TokenUsage? = usage, totalMs: Long? = null) {
        usage ?: return
        val spent = RequestCost.of(usage, model) { price(providerId, it, RequestCost.sentAt(clock(), totalMs)) }
        val counted = TaskBudget.budgetTokens(usage)
        val estimated = (counted - (reported?.let(TaskBudget::budgetTokens) ?: 0)).coerceAtLeast(0)
        synchronized(lock) {
            tokens += counted
            estimatedTokens += estimated
            cost += spent?.usd ?: 0.0
            if (spent == null || spent.atLeast) costPartial = true
            if (spent?.rough == true) costRough = true
            requests++
            if (spent?.charged == true) chargedRequests++
            if (usage.cacheWrite > 0 && estimatedWrites(providerId, model)) writesEstimated = true
        }
        onChange(this)
    }

    /** The limit this task has reached, or null. Tokens are checked first, then cost, then time. */
    fun exceeded(): BudgetLimit? = synchronized(lock) {
        val tokenLimit = budget.tokens
        val dollars = costLimit
        val minutes = budget.minutes
        when {
            tokenLimit != null && tokens >= tokenLimit + extraTokens -> BudgetLimit.TOKENS
            dollars != null && cost >= dollars + extraCost -> BudgetLimit.COST
            minutes != null && elapsedLocked() >= minutes * MINUTE + extraMs -> BudgetLimit.TIME
            else -> null
        }
    }

    /**
     * The user chose Continue: [limit] grows by increments of the budget's own size, one more than it takes to pass
     * what's spent. Usually that's one; a step that overshot by several (helpers record into the same budget) gets
     * them all at once, so the user isn't asked again with no work in between.
     */
    fun extend(limit: BudgetLimit) {
        synchronized(lock) {
            when (limit) {
                BudgetLimit.TOKENS -> budget.tokens?.takeIf { it > 0 }?.let { step ->
                    extraTokens += step * (1 + ((tokens - (step + extraTokens)) / step).coerceAtLeast(0))
                }
                BudgetLimit.COST -> budget.costUsd?.takeIf { it > 0 }?.let { step ->
                    extraCost += step * (1 + kotlin.math.floor((cost - (step + extraCost)) / step + 1e-9).coerceAtLeast(0.0))
                }
                BudgetLimit.TIME -> budget.minutes?.takeIf { it > 0 }?.let { m ->
                    val step = m * MINUTE
                    extraMs += step * (1 + ((elapsedLocked() - (step + extraMs)) / step).coerceAtLeast(0))
                }
            }
        }
        onChange(this)
    }

    /**
     * Runs [block] (waiting for an approval, an answer or the budget prompt) without counting its time
     * against the time limit. Waits may overlap (a helper and the chat asking at once); time counts
     * again once none is open.
     */
    suspend fun <T> waitingForUser(block: suspend () -> T): T {
        synchronized(lock) { if (waits++ == 0) waitStartedAt = clock() }
        try {
            return block()
        } finally {
            synchronized(lock) { if (--waits == 0) waitedMs += clock() - waitStartedAt }
            onChange(this)
        }
    }

    private fun elapsedLocked(): Long {
        val open = if (waits > 0) clock() - waitStartedAt else 0L
        return (clock() - startedAt - waitedMs - open).coerceAtLeast(0)
    }

    fun meter(): BudgetMeter = synchronized(lock) {
        val charged = ChargedPart.of(chargedRequests, requests)
        BudgetMeter(
            tokens = tokens,
            tokenLimit = budget.tokens?.let { it + extraTokens },
            costUsd = cost.takeIf { costKnown || charged == ChargedPart.ALL },
            costLimit = costLimit?.let { it + extraCost },
            elapsedMs = elapsedLocked(),
            timeLimitMs = budget.minutes?.let { it * MINUTE + extraMs },
            costUnavailable = costUnavailable.takeIf { budget.costUsd != null && !costKnown },
            costPartial = costPartial && costKnown,
            costRough = costRough && costKnown,
            costCharged = charged,
            writesEstimated = writesEstimated,
            estimatedTokens = estimatedTokens,
        )
    }

    /** "Paused: reached the 200k-token budget for this task." */
    fun pauseMessage(limit: BudgetLimit): String = reached(limit, paused = true).english

    /** "Stopped: reached the 200k-token budget for this task." */
    fun stopMessage(limit: BudgetLimit): String = reached(limit, paused = false).english

    /** [pauseMessage] or [stopMessage] as data, for the chat to word in the user's language. */
    fun reached(limit: BudgetLimit, paused: Boolean): BudgetReached =
        BudgetReached(limit, paused, tokens = budget.tokens ?: 0, costUsd = budget.costUsd ?: 0.0, minutes = budget.minutes ?: 0)

    /** "200k-token", "$2.00", "30-minute": the size of one increment of [limit]. */
    fun describe(limit: BudgetLimit): String = reached(limit, paused = false).size

    companion object {
        const val MINUTE = 60_000L

        /** "950", "38k", "1.2M". */
        fun compactTokens(n: Long): String = when {
            n < 1_000 -> "$n"
            n < 1_000_000 -> if (n < 10_000 && n % 1_000 != 0L) String.format(java.util.Locale.US, "%.1fk", n / 1_000.0) else "${n / 1_000}k"
            else -> String.format(java.util.Locale.US, "%.1fM", n / 1_000_000.0).replace(".0M", "M")
        }

        /** "$0.42", "$12.50"; amounts under a cent show as "<$0.01". */
        fun usd(amount: Double): String = when {
            amount <= 0.0 -> "$0.00"
            amount < 0.01 -> "<$0.01"
            else -> String.format(java.util.Locale.US, "$%.2f", amount)
        }
    }
}

/**
 * A task reached [limit] of its budget and [paused] (else stopped): one increment of the budget's own
 * size, [tokens], [costUsd] or [minutes]. [english] is the chat's notice and the Activity entry's words.
 */
data class BudgetReached(val limit: BudgetLimit, val paused: Boolean, val tokens: Long, val costUsd: Double, val minutes: Int) {
    /** "200k-token", "$2.00 cost", "30-minute". */
    val size: String get() = when (limit) {
        BudgetLimit.TOKENS -> "${RunBudget.compactTokens(tokens)}-token"
        BudgetLimit.COST -> "${RunBudget.usd(costUsd)} cost"
        BudgetLimit.TIME -> "$minutes-minute"
    }

    /** "Paused: reached the 200k-token budget for this task.", or "Stopped: …". */
    val english: String get() = "${if (paused) "Paused" else "Stopped"}: reached the $size budget for this task."
}

/** Asks the user what to do when a task reached a limit; true to continue (one more increment), false to stop. */
fun interface BudgetGate {
    suspend fun onLimit(budget: RunBudget, limit: BudgetLimit): Boolean
}

/** How a task's budget reads in the chat and in Activity. */
object BudgetText {
    /**
     * The chip beside the context meter: "38k / 200k", else "$0.12 / $1.00", else "4m / 30m"; "~38k / 200k" when part
     * of the spend is Locus's estimate ([BudgetMeter.estimatedTokens]).
     */
    fun chip(m: BudgetMeter): String? = when {
        m.tokenLimit != null -> "${about(m, "~")}${RunBudget.compactTokens(m.tokens)} / ${RunBudget.compactTokens(m.tokenLimit)}"
        m.costLimit != null && m.costUsd != null -> "${about(m, "~")}${RunBudget.usd(m.costUsd)} / ${RunBudget.usd(m.costLimit)}"
        m.timeLimitMs != null -> "${minutes(m.elapsedMs)} / ${minutes(m.timeLimitMs)}"
        else -> null
    }

    /** The chip read aloud: "38k of 200k tokens used", "$0.12 of $1.00 used", "4m of 30m used"; "about 38k of …" when estimated. */
    fun spokenChip(m: BudgetMeter): String? = when {
        m.tokenLimit != null -> "${about(m, "about ")}${RunBudget.compactTokens(m.tokens)} of ${RunBudget.compactTokens(m.tokenLimit)} tokens used"
        m.costLimit != null && m.costUsd != null -> "${about(m, "about ")}${RunBudget.usd(m.costUsd)} of ${RunBudget.usd(m.costLimit)} used"
        m.timeLimitMs != null -> "${minutes(m.elapsedMs)} of ${minutes(m.timeLimitMs)} used"
        else -> null
    }

    /** The task's current limits: "200k tokens · $1.00 · 30m"; null when it has none. */
    fun limits(m: BudgetMeter): String? = listOfNotNull(
        m.tokenLimit?.let { "${RunBudget.compactTokens(it)} tokens" },
        m.costLimit?.let { RunBudget.usd(it) },
        m.timeLimitMs?.let { minutes(it) },
    ).takeIf { it.isNotEmpty() }?.joinToString(" · ")

    /** "201k tokens · about $0.84 · 6m 12s"; "about 201k tokens · …" when part of it is Locus's estimate. */
    fun used(m: BudgetMeter): String = listOfNotNull(
        "${about(m, "about ")}${RunBudget.compactTokens(m.tokens)} tokens",
        m.costUsd?.let { "${if (m.costCharged == ChargedPart.ALL) "" else "about "}${RunBudget.usd(it)}${if (m.costPartial) " or more" else ""}" },
        duration(m.elapsedMs),
    ).joinToString(" · ")

    /** "6m 12s", "45s", "1h 05m". */
    fun duration(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m ${(s % 60).toString().padStart(2, '0')}s"
            else -> "${s / 3600}h ${((s % 3600) / 60).toString().padStart(2, '0')}m"
        }
    }

    /** [mark] when part of the spend is Locus's estimate ([BudgetMeter.estimatedTokens]), else nothing. */
    private fun about(m: BudgetMeter, mark: String) = if (m.estimatedTokens > 0) mark else ""

    private fun minutes(ms: Long) = if (ms < 3_600_000) "${ms / 60_000}m" else "${ms / 3_600_000}h ${((ms % 3_600_000) / 60_000).toString().padStart(2, '0')}m"

    /** The Activity entry's arguments: which event, which limit, and the budget's size. */
    fun entryArgs(budget: dev.locus.core.model.TaskBudget, limit: BudgetLimit?): String = kotlinx.serialization.json.buildJsonObject {
        put("event", kotlinx.serialization.json.JsonPrimitive(if (limit == null) "summary" else "paused"))
        limit?.let { put("limit", kotlinx.serialization.json.JsonPrimitive(it.name.lowercase())) }
        budget.tokens?.let { put("tokens", kotlinx.serialization.json.JsonPrimitive(it)) }
        budget.costUsd?.let { put("cost_usd", kotlinx.serialization.json.JsonPrimitive(it)) }
        budget.minutes?.let { put("minutes", kotlinx.serialization.json.JsonPrimitive(it)) }
    }.toString()
}
