package dev.locus.core.model

/**
 * How a task ended: one user message and everything it set off, helpers included. [wire] is what the
 * database stores (`task_runs.outcome`); values may be added but never renamed.
 */
enum class TaskOutcome(val wire: String) {
    DONE("done"),

    /** The user tapped Stop (or a scheduled run hit its time limit). */
    STOPPED("stopped"),

    /** The task reached its budget and the user (or, with nobody to ask, the rule) said stop. */
    BUDGET("budget"),
    FAILED("failed"),

    /** The model declined the request. */
    REFUSED("refused"),

    /** A scheduled run used all its steps. */
    STEP_LIMIT("step_limit"),

    /** Locus was closed (or killed) before the task ended. */
    INTERRUPTED("interrupted"),

    /** The model kept calling tools it couldn't use, so Locus stopped the task (ToolLoopGuard). */
    TOOL_LOOP("tool_loop"),

    /**
     * Nobody answered an approval in time, so the run parked (docs/design/approvals-waiting.md, "Parked approvals"):
     * it waits for the user's answer, which resumes it as a task of its own.
     */
    PARKED("parked"),
    ;

    companion object {
        fun parse(wire: String?): TaskOutcome? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * The one thing stored per task (database v14): when it ran and how it ended. Everything else on its
 * receipt is worked out from what's already kept (messages, the audit log, tracked changes, usage
 * events). [endedAt] and [outcome] are null while the task runs. UI only: never sent to a model.
 */
data class TaskRecord(
    val id: String,
    val conversationId: String,
    val startedAt: Long,
    val endedAt: Long? = null,
    val outcome: TaskOutcome? = null,
    /** Why it failed, the budget pause's wording, the step count; null when there's nothing to add. */
    val detail: String? = null,
)

/**
 * A finished task at a glance (see docs/design/task-receipt.md): outcome, time, models, tokens and
 * cost, files changed, checks, approvals, outside content and helpers. Computed, never stored.
 */
data class TaskReceipt(
    val taskId: String,
    val conversationId: String,
    val outcome: TaskOutcome,
    val detail: String?,
    val startedAt: Long,
    val endedAt: Long,
    /** Model requests the chat's own agent made (helpers' aren't counted here). */
    val steps: Int,
    val models: List<ReceiptModel>,
    val tokens: ReceiptTokens,
    /** Estimated from models.dev prices; null when no request's price is known. */
    val cost: ReceiptCost?,
    /** Paths changed and still standing (undone ones aren't counted). */
    val files: Int,
    /** The turns whose changes card lists those files ([dev.locus.core.agent.tools.ChangeOwner.turnId]), oldest first. */
    val changeTurns: List<String>,
    /** Build and test runs, in order, wherever they ran: here, over SSH, by a helper, by a project rule. */
    val checks: List<ReceiptCheck>,
    val approvals: ReceiptApprovals,
    /** What outside content the run had read ([dev.locus.core.agent.Taint] sources, as labels); empty for a clean run. */
    val outsideContent: List<String>,
    /** The run started tainted: earlier messages in the chat had read outside content. */
    val taintedFromStart: Boolean,
    /** Helpers it started, by profile ("researcher"). */
    val helpers: List<String>,
    /** Each helper it started: its model and what its requests in this task cost (docs/design/cost.md). */
    val helperRuns: List<ReceiptHelper> = emptyList(),
    /** The last message of the task on the chat's shown branch: the receipt goes under its turn. */
    val afterMessageId: String,
    /** Set when the task ran a saved workflow: its name and how each success check went (docs/design/workflows.md). */
    val workflow: ReceiptWorkflow? = null,
    /**
     * Set when the completion check fired in this task (core/agent `CompletionCheck`): how many open
     * items Locus asked the agent to finish or report. Null when it didn't.
     */
    val completionCheck: Int? = null,
    /**
     * Set when the task carried out a plan the user approved (docs/design/plan-run.md): the task that proposed
     * it, so the receipt shows what planning and running cost together, each on its own model. Null otherwise.
     */
    val plan: ReceiptPlan? = null,
    /**
     * The task parked ([TaskOutcome.PARKED]) and its approval can still be answered. False once it was approved, declined,
     * dismissed, expired or stopped: the record keeps how the task ended, and this says whether anything still waits.
     */
    val waiting: Boolean = false,
    /**
     * A command ran that may have tested the code, and Locus can't tell how that went (one still running on a machine, a
     * script of the project's own): then nothing says that no tests ran, or that all is well.
     */
    val checksUnknown: Boolean = false,
) {
    /** How each kind of check ended ([dev.locus.core.model.checkEnds]). */
    val checkEnds: List<CheckEnd> get() = checkEnds(checks)
    val durationMs: Long get() = (endedAt - startedAt).coerceAtLeast(0)
    val tainted: Boolean get() = outsideContent.isNotEmpty()
}

/** A model that answered part of the task, and in what role. */
data class ReceiptModel(val name: String, val kind: Kind = Kind.CHAT, val standingInFor: String? = null) {
    enum class Kind { CHAT, BACKUP, HELPER, REVIEWER, SUMMARY }
}

/**
 * Tokens over every request of the task. [input] is whole prompts, cached parts included. [estimated]: how many of
 * [input] + [output] are Locus's estimate, for requests that broke off before the provider reported them.
 */
data class ReceiptTokens(val input: Long = 0, val output: Long = 0, val cacheRead: Long = 0, val requests: Int = 0, val estimated: Long = 0) {
    /** The share of prompt tokens read from the provider's cache, 0–100; null with no input. */
    val cachedPercent: Int? get() = if (input <= 0) null else ((cacheRead.coerceAtMost(input) * 100.0) / input).toInt()
}

/** One helper of a task: its label ("Researcher #1"), the model it ran on, and its cost (null: no price known). */
data class ReceiptHelper(val label: String, val model: String?, val cost: ReceiptCost?)

/**
 * The task that proposed the plan a task carried out: the models that wrote it ([models], the chat's own and
 * any backup), its [cost] (null: no price known) and its [requests].
 */
data class ReceiptPlan(val models: List<String>, val cost: ReceiptCost?, val requests: Int)

/**
 * Estimated dollars. [partial]: some requests, or a part of one ([RequestCost.atLeast]), had no known price, so it's a floor. [writesEstimated]:
 * some requests' cache writes are Locus's estimate from the prompt size (Gemini 4, which doesn't report them).
 * [rough]: some were priced at other rates than they ran at ([RequestCost.rough]). [charged]: how much of it is no estimate.
 */
data class ReceiptCost(
    val usd: Double,
    val partial: Boolean,
    val writesEstimated: Boolean = false,
    val rough: Boolean = false,
    val charged: ChargedPart = ChargedPart.NONE,
)

/**
 * One build, test or check run: [messageId] and [callId] find its card in the chat. [passed] null: it timed out.
 * [uncertain]: it exited 0 but its status can't be trusted (a pipe, a `;` chain) or its output listed failures, so it
 * doesn't count as passed ([Verification.Verdict.UNCERTAIN]).
 *
 * [outdatedBy]: it passed, but files that matter changed after it (core/agent `StaleChecks`), so it no longer
 * vouches for the code: the first few paths, [outdatedCount] of them in all. [mayBeOutdated]: it passed and no
 * tracked change came after it, but a later command whose changes aren't tracked in this chat may have changed files.
 *
 * [tests]: how many passed, or failed, when the runner said. [scope]: what it ran on. [place]: where it ran (the machine and
 * folder); a pass in one place says nothing about another. [inChat]: it has a card in this chat; a helper's or a project
 * rule's run has none.
 */
data class ReceiptCheck(
    val messageId: String,
    val callId: String,
    val kind: Verification.Kind,
    val passed: Boolean?,
    val uncertain: Boolean = false,
    val outdatedBy: List<String> = emptyList(),
    val outdatedCount: Int = outdatedBy.size,
    val mayBeOutdated: Boolean = false,
    val tests: Int? = null,
    val scope: Verification.Scope? = null,
    val place: String = "",
    val inChat: Boolean = true,
) {
    /** Passed, the status can be trusted, and nothing that matters changed after it. */
    val confirmed: Boolean get() = passed == true && !uncertain && !outdated

    /** It passed, then files changed. */
    val outdated: Boolean get() = outdatedBy.isNotEmpty()
}

/**
 * The task's decisions as Activity has them: [approved] and [declined] are the calls the user was
 * asked about; [blocked] were refused by a policy or the safety reviewer without asking.
 */
data class ReceiptApprovals(val approved: Int = 0, val declined: Int = 0, val blocked: Int = 0) {
    val asked: Int get() = approved + declined

    companion object {
        val APPROVED = setOf(ApprovalDecision.USER_APPROVED)
        val DECLINED = setOf(ApprovalDecision.USER_DENIED)
        val ASKED = APPROVED + DECLINED
        val BLOCKED = setOf(ApprovalDecision.POLICY_DENIED, ApprovalDecision.REVIEWER_DENIED)
    }
}

/**
 * Activity narrowed to one task: its chat and helpers, its time span, and the [decisions] a receipt's
 * approval line counts ([label] names it, e.g. "You approved").
 */
data class TaskActivityFilter(
    val conversationId: String,
    val since: Long,
    val until: Long,
    val decisions: Set<ApprovalDecision>,
    val label: String,
)
