package dev.locus.core.agent

import dev.locus.core.model.AuditEntry
import dev.locus.core.model.CheckState
import dev.locus.core.model.ChargedPart
import dev.locus.core.model.Message
import dev.locus.core.model.ModelNames
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.ReceiptApprovals
import dev.locus.core.model.ReceiptCheck
import dev.locus.core.model.ReceiptCost
import dev.locus.core.model.ReceiptHelper
import dev.locus.core.model.ReceiptModel
import dev.locus.core.model.ReceiptPlan
import dev.locus.core.model.AgentControlTools
import dev.locus.core.model.ReceiptTokens
import dev.locus.core.model.RequestCost
import dev.locus.core.model.Role
import dev.locus.core.model.SubagentTools
import dev.locus.core.model.TASK_BUDGET_ENTRY
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskReceipt
import dev.locus.core.model.TaskRecord
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.UsageSource
import dev.locus.core.model.Verification
import dev.locus.core.model.worstEnd
import dev.locus.core.model.ReceiptWorkflow
import dev.locus.core.agent.workflow.WorkflowChecks
import dev.locus.core.agent.workflow.WorkflowRender

/**
 * Builds task receipts from what Locus already keeps (see docs/design/task-receipt.md): the stored
 * [TaskRecord] says when a task ran and how it ended; the rest comes from the chat's messages on the
 * shown branch, the audit log, tracked changes, helpers' messages and side requests within that time.
 * Pure, so every field is tested from fixtures. Receipts are UI only and never reach a model.
 */
object TaskReceipts {
    /** Activity entries that record something other than a tool decision. */
    private val NOT_DECISIONS = setOf(TASK_BUDGET_ENTRY, dev.locus.core.model.ProjectRules.ENTRY, dev.locus.core.model.REPLY_REPORT_ENTRY)


    /** One model request: who answered, what it used, when it was stored. */
    data class Usage(
        val providerId: String?,
        val model: String?,
        val usage: TokenUsage?,
        val at: Long,
        val source: UsageSource = UsageSource.CHAT,
        /** For a backup model's reply: the chat's own model it stood in for. */
        val fallbackFrom: String? = null,
        /** The reply's format, where it is stored (messages); null for usage log rows. */
        val format: dev.locus.core.model.ApiFormat? = null,
        /** How long it took, when stored: it's priced at the time it was sent ([RequestCost.sentAt]). */
        val totalMs: Long? = null,
    ) {
        /** Gemini 4 reports no cache writes: those in [counts] are Locus's estimate (GeminiCacheWrites), and the receipt says so. */
        fun writesEstimated(counts: TokenUsage): Boolean = counts.cacheWrite > 0 && dev.locus.core.llm.GeminiCacheWrites.estimated(format, model)

        fun cost(counts: TokenUsage, price: (String?, String?, Long) -> ModelPrice?): RequestCost? =
            RequestCost.of(counts, model) { price(providerId, it, RequestCost.sentAt(at, totalMs)) }
    }

    /** A helper chat: the parent's call that started it, its profile, and its requests. */
    data class Helper(val conversationId: String, val parentCallId: String?, val label: String, val requests: List<Usage>)

    /**
     * Receipts for every finished task in [records] that left something on [path] (the chat's shown
     * branch, oldest first). Tasks still running, and tasks whose messages are on another branch, have none.
     */
    fun build(
        records: List<TaskRecord>,
        path: List<Message>,
        audit: List<AuditEntry> = emptyList(),
        /** Paths each turn changed and still stand, by turn id (the turn's first message after the user's). */
        changes: Map<String, List<String>> = emptyMap(),
        helpers: List<Helper> = emptyList(),
        /** Requests that aren't messages (compaction, the safety reviewer…), from the usage log. */
        side: List<Usage> = emptyList(),
        price: (providerId: String?, model: String?, at: Long) -> ModelPrice? = { _, _, _ -> null },
        /**
         * The chat's replies on other branches than [path] (Compare models answers one message on two), counted
         * in the task they were written in: its tokens, cost and models, so a comparison's receipt shows both.
         */
        otherBranches: List<Usage> = emptyList(),
        /**
         * The chat's tracked changes one by one, by turn id: what marks a passing run out of date ([StaleChecks]). Empty
         * (no history): no run is.
         */
        changeLog: Map<String, List<CodeChange>> = emptyMap(),
        /** The chat's project folder and what's tracked in it, for [StaleChecks]. */
        stale: StaleChecks.Scope = StaleChecks.Scope(),
    ): List<TaskReceipt> {
        if (records.isEmpty() || path.isEmpty()) return emptyList()
        // By message and call (dev.locus.core.model.ToolPairs): ids repeat in chats saved before they were unique.
        val results = dev.locus.core.model.ToolPairs.results(path)
        // A turn has tracked rows when either list names it (undone rows are in the change log only).
        val log = StaleInputs(changeLog, stale, changeLog.filterValues { it.isNotEmpty() }.keys + changes.filterValues { it.isNotEmpty() }.keys)
        val built = records.sortedBy { it.startedAt }.mapNotNull { receipt(it, path, results, audit, changes, helpers, side, price, otherBranches, log) }
        return withPlans(built, path)
    }

    /**
     * A task that starts with the user's approval of a plan ([AgentControlTools.PLAN_APPROVED]) gets the task
     * before it, the one that proposed the plan, as its [TaskReceipt.plan] (docs/design/plan-run.md): planning
     * and running often use different models, and the receipt shows both, each at its own price.
     */
    private fun withPlans(receipts: List<TaskReceipt>, path: List<Message>): List<TaskReceipt> = receipts.mapIndexed { i, r ->
        val before = receipts.getOrNull(i - 1) ?: return@mapIndexed r
        val first = path.firstOrNull { it.createdAt in r.startedAt..r.endedAt } ?: return@mapIndexed r
        if (first.role != Role.USER || first.userText.trim() != AgentControlTools.PLAN_APPROVED) return@mapIndexed r
        val proposed = path.any { m ->
            m.role == Role.ASSISTANT && m.createdAt in before.startedAt..before.endedAt &&
                m.toolCalls.any { c -> dev.locus.core.model.DiscoveryTools.unwrap(c.name, c.argumentsJson).first == AgentControlTools.PLAN_PROPOSE }
        }
        if (!proposed) return@mapIndexed r
        val models = before.models.filter { it.kind == ReceiptModel.Kind.CHAT || it.kind == ReceiptModel.Kind.BACKUP }.map { it.name }.distinct()
        r.copy(plan = ReceiptPlan(models, before.cost, before.tokens.requests))
    }

    /**
     * Marks the receipt whose approval still waits ([TaskReceipt.waiting]): the parked task that wrote the message [path]
     * ends on, while that message holds [waitingCall], the call the chat is parked on now (null: none). By message, not
     * by the last parked record: a resumed task that parks on the same call again leaves no message of its own.
     */
    fun markWaiting(receipts: List<TaskReceipt>, path: List<Message>, waitingCall: String?): List<TaskReceipt> {
        val step = path.lastOrNull { m -> m.parts.none { it is dev.locus.core.model.Part.Checkpoint } }
            ?.takeIf { m -> waitingCall != null && m.toolCalls.any { it.id == waitingCall } } ?: return receipts
        return receipts.map { r -> if (r.outcome == TaskOutcome.PARKED && step.createdAt in r.startedAt..r.endedAt) r.copy(waiting = true) else r }
    }

    /**
     * What planning and running cost together, for a task with a [TaskReceipt.plan]: the sum where either is
     * known, a floor ([ReceiptCost.partial]) when one isn't. Null without a plan or with no price at all.
     */
    fun withPlanCost(r: TaskReceipt): ReceiptCost? {
        val plan = r.plan ?: return null
        val parts = listOf(plan.cost, r.cost)
        if (parts.all { it == null }) return null
        return ReceiptCost(parts.sumOf { it?.usd ?: 0.0 }, partial = parts.any { it == null || it.partial }, writesEstimated = parts.any { it?.writesEstimated == true }, rough = parts.any { it?.rough == true }, charged = chargedPart(parts))
    }

    private fun chargedPart(parts: List<ReceiptCost?>): ChargedPart = when {
        parts.all { it?.charged == ChargedPart.ALL } -> ChargedPart.ALL
        parts.all { it == null || it.charged == ChargedPart.NONE } -> ChargedPart.NONE
        else -> ChargedPart.SOME
    }

    private fun receipt(
        record: TaskRecord,
        path: List<Message>,
        results: Map<String, dev.locus.core.model.Part.ToolResult>,
        audit: List<AuditEntry>,
        changes: Map<String, List<String>>,
        helpers: List<Helper>,
        side: List<Usage>,
        price: (String?, String?, Long) -> ModelPrice?,
        otherBranches: List<Usage> = emptyList(),
        log: StaleInputs = StaleInputs(),
    ): TaskReceipt? {
        val end = record.endedAt ?: return null
        val outcome = record.outcome ?: return null
        val start = record.startedAt
        fun inTask(at: Long) = at in start..end
        val messages = path.filter { inTask(it.createdAt) }
        if (messages.isEmpty()) return null
        val replies = messages.filter { it.role == Role.ASSISTANT }
        val callIds = replies.flatMapTo(HashSet()) { m -> m.toolCalls.map { it.id } }
        val started = helpers.filter { it.parentCallId != null && it.parentCallId in callIds }

        val requests = replies.map { Usage(it.reply?.providerId, it.reply?.model, it.usage, it.createdAt, UsageSource.CHAT, it.reply?.fallbackFrom, it.format, it.reply?.totalMs) } +
            started.flatMap { h -> h.requests.filter { inTask(it.at) }.map { it.copy(source = UsageSource.HELPER) } } +
            side.filter { inTask(it.at) } +
            otherBranches.filter { inTask(it.at) }

        val counted = requests.mapNotNull { r -> r.usage?.let { r to it } }
        // A summary the provider wrote inside a request (server-side compaction) was billed as a request of its own.
        val billed = counted.flatMap { it.second.billedParts }
        val tokens = ReceiptTokens(
            input = billed.sumOf { it.input.toLong() },
            output = billed.sumOf { it.output.toLong() },
            cacheRead = billed.sumOf { it.cacheRead.toLong() },
            requests = billed.size,
            estimated = billed.sumOf { it.estimated.toLong() },
        )
        val prices = counted.map { (r, u) -> r.cost(u, price) }
        val cost = costOf(prices)?.copy(writesEstimated = counted.any { (r, u) -> r.writesEstimated(u) })
        // Per helper: its requests within this task, each at its own model's price.
        val helperRuns = started.map { h ->
            val own = h.requests.filter { inTask(it.at) }
            val ownCounted = own.mapNotNull { r -> r.usage?.let { r to it } }
            ReceiptHelper(
                label = h.label,
                model = own.lastOrNull { !it.model.isNullOrBlank() }?.model,
                cost = costOf(ownCounted.map { (r, u) -> r.cost(u, price) }),
            )
        }

        val ids = messages.map { it.id }
        val changeTurns = ids.filter { changes[it].orEmpty().isNotEmpty() }
        val files = changeTurns.flatMap { changes[it].orEmpty() }.toSet().size

        val taskAudit = audit.filter { inTask(it.startedAt) }
        val own = TaskChecks.own(replies, results, taskAudit.filter { it.conversationId == record.conversationId })
        val elsewhere = TaskChecks.elsewhere(taskAudit, started.mapTo(HashSet()) { it.conversationId })
        val found = TaskChecks.of(own, elsewhere)
        // A passing run that files changed after isn't a pass any more (docs/design/task-receipt.md, "When a result is out of date").
        val checks = ReceiptStaleness.mark(found.checks, path, results, audit, record, log, elsewhere)
        // A helper that worked in steps and left nothing in Activity: what it ran isn't known.
        val silent = started.any { h -> h.requests.count { inTask(it.at) } > 1 && taskAudit.none { it.conversationId == h.conversationId } }

        val chats = started.mapTo(HashSet()) { it.conversationId } + record.conversationId
        val decisions = taskAudit.filter { it.conversationId in chats && it.toolName !in NOT_DECISIONS }.map { it.decision }
        val approvals = ReceiptApprovals(
            approved = decisions.count { it in ReceiptApprovals.APPROVED },
            declined = decisions.count { it in ReceiptApprovals.DECLINED },
            blocked = decisions.count { it in ReceiptApprovals.BLOCKED },
        )

        // What the run read itself, and what it started with: a run is tainted by everything its model saw.
        val before = path.filter { it.createdAt < start }
        val inherited = Taint.sourcesIn(Compaction.modelContext(before))
        val read = Taint.sourcesIn(messages)
        val outside = (inherited + read).map(::sourceLabel).distinct().sorted()

        return TaskReceipt(
            taskId = record.id,
            conversationId = record.conversationId,
            outcome = outcome,
            detail = record.detail,
            startedAt = start,
            endedAt = end,
            steps = replies.size,
            models = models(requests),
            tokens = tokens,
            cost = cost,
            files = files,
            changeTurns = changeTurns,
            checks = checks,
            checksUnknown = found.unknown || silent && checks.isEmpty(),
            approvals = approvals,
            outsideContent = outside,
            taintedFromStart = inherited.isNotEmpty(),
            helpers = started.map { it.label },
            helperRuns = helperRuns,
            afterMessageId = messages.last().id,
            workflow = workflow(messages, checks, changeTurns.flatMap { changes[it].orEmpty() }.distinct()),
            completionCheck = messages.firstNotNullOfOrNull(CompletionCheck::openItemsIn),
        )
    }

    /**
     * A workflow run's checks (docs/design/workflows.md): the plan rides on the task's first message;
     * its checks are judged from the task's runs, changes and last reply.
     */
    private fun workflow(messages: List<Message>, checks: List<ReceiptCheck>, changed: List<String>): ReceiptWorkflow? {
        val plan = messages.firstNotNullOfOrNull { WorkflowRender.planIn(it) } ?: return null
        val reply = messages.lastOrNull { it.role == Role.ASSISTANT && it.text.isNotBlank() }?.text
        return ReceiptWorkflow(plan.id, plan.name, WorkflowChecks.evaluate(plan.checks, checks, reply, changed, written(messages)))
    }

    /** What the task wrote with write_file calls that succeeded, by path, the last write of a path winning. */
    private fun written(messages: List<Message>): Map<String, String> {
        val ok = messages.flatMap { m -> m.parts.filterIsInstance<dev.locus.core.model.Part.ToolResult>() }.filter { !it.isError }.map { it.callId }.toSet()
        val out = LinkedHashMap<String, String>()
        messages.flatMap { m -> m.parts.filterIsInstance<dev.locus.core.model.Part.ToolCall>() }
            .filter { it.name == "write_file" && it.id in ok }
            .forEach { call ->
                val args = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(call.argumentsJson) as? kotlinx.serialization.json.JsonObject }.getOrNull() ?: return@forEach
                val path = (args["path"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return@forEach
                val content = (args["content"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return@forEach
                out.remove(path)
                out[path] = content
            }
        return out
    }

    /** "Workflow checks: 2 of 3 passed". Null without checks. */
    fun workflowChecksLabel(r: TaskReceipt): String? {
        val w = r.workflow?.takeIf { it.checks.isNotEmpty() } ?: return null
        return "${w.passed} of ${w.checks.size} checks passed"
    }

    /** Each model once, in the order it first answered, with its role. */
    private fun models(requests: List<Usage>): List<ReceiptModel> = requests.mapNotNull { r ->
        val name = r.model?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        when (r.source) {
            UsageSource.CHAT -> if (r.fallbackFrom != null && !dev.locus.core.model.ModelRouter.isRouter(r.fallbackFrom)) ReceiptModel(name, ReceiptModel.Kind.BACKUP, r.fallbackFrom) else ReceiptModel(name)
            UsageSource.HELPER -> ReceiptModel(name, ReceiptModel.Kind.HELPER)
            UsageSource.REVIEWER -> ReceiptModel(name, ReceiptModel.Kind.REVIEWER)
            UsageSource.COMPACTION -> ReceiptModel(name, ReceiptModel.Kind.SUMMARY)
            else -> null
        }
    }.distinct()

    /** A taint source (a tool name, or a note from [Taint.sourcesIn]) in plain words. */
    fun sourceLabel(source: String): String = OutsideSource.of(source)?.label ?: source

    /** The kinds of outside content a receipt names, by their [label] ([TaskReceipt.outsideContent] holds the labels). */
    enum class OutsideSource(val label: String) {
        WEB_SEARCH("web search"),
        WEB_PAGES("web pages"),
        WIKIPEDIA("Wikipedia"),
        CONNECTORS("connectors"),
        EMAIL("email"),
        GITHUB("GitHub"),
        COMMAND_OUTPUT("command output"),
        REMOTE_MACHINES("remote machines"),
        HELPER_REPORTS("helpers' reports"),

        /** Memory notes saved after reading outside content ([dev.locus.core.agent.home.MemoryTrust]). */
        MEMORY_NOTES("memory notes from outside content"),

        /** Passages of replies the user quoted, from a chat that had read outside content ([QuotedReplies.SOURCE]). */
        QUOTED_REPLIES("quoted replies"),

        /** The user's own chats read back, ones that had read outside content ([EarlierChats.SOURCE]). */
        EARLIER_CHATS("earlier chats"),

        /** Workspace files that came from outside ([FileOrigin]). */
        FILES("files from outside"),

        /** Recordings attached to the chat ([Taint.AUDIO_SOURCE]). */
        RECORDINGS("recordings"),
        ;

        companion object {
            /** The kind of [source] (a tool name or a note), or null for one with no words of its own. */
            fun of(source: String): OutsideSource? = when {
                source == "web_search" -> WEB_SEARCH
                source == "fetch_url" || source == "web_read" || source.startsWith("browser_") -> WEB_PAGES
                source == "wikipedia" -> WIKIPEDIA
                source.startsWith("mcp_") || source.startsWith("connector_") -> CONNECTORS
                source.startsWith("email_") -> EMAIL
                source.startsWith("github_") -> GITHUB
                source == "run_command" || source.startsWith("linux_") || FileOrigin.isOwnOutput(source) -> COMMAND_OUTPUT
                source.startsWith("ssh_") -> REMOTE_MACHINES
                SubagentTools.isAgentTool(source) || source == "a helper's report" -> HELPER_REPORTS
                source.startsWith(dev.locus.core.agent.home.MemoryTrust.SOURCE_PREFIX) -> MEMORY_NOTES
                source == QuotedReplies.SOURCE -> QUOTED_REPLIES
                source == EarlierChats.SOURCE -> EARLIER_CHATS
                source.startsWith(FileOrigin.SOURCE_PREFIX) -> FILES
                source == Taint.AUDIO_SOURCE -> RECORDINGS
                else -> null
            }

            /** The kind a receipt's [label] names, or null for a source shown as it is. */
            fun ofLabel(label: String): OutsideSource? = entries.firstOrNull { it.label == label }
        }
    }

    // ---- Words -----------------------------------------------------------------------------------

    /** "Done", "Stopped by you", "Paused at budget", "Failed"… */
    fun outcomeLabel(r: TaskReceipt): String = when (r.outcome) {
        TaskOutcome.DONE -> "Done"
        TaskOutcome.STOPPED -> if (r.detail == null) "Stopped by you" else "Stopped"
        TaskOutcome.BUDGET -> "Paused at budget"
        TaskOutcome.FAILED -> "Failed"
        TaskOutcome.REFUSED -> "Model declined"
        TaskOutcome.STEP_LIMIT -> "Step limit reached"
        TaskOutcome.INTERRUPTED -> "Interrupted"
        TaskOutcome.TOOL_LOOP -> "Stopped"
        TaskOutcome.PARKED -> if (r.waiting) "Waiting for your approval" else "Paused for your approval"
    }

    /** The outcome with its reason: "Failed: the provider refused the key". */
    fun outcomeLine(r: TaskReceipt): String {
        // The budget's own wording starts "Stopped: …" or "Paused: …"; the label already says that.
        val detail = r.detail?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.removeSuffix(".")
            ?.removePrefix("Stopped: ")?.removePrefix("Paused: ")
        return if (detail.isNullOrEmpty()) outcomeLabel(r) else "${outcomeLabel(r)}: $detail"
    }

    /** "4m 12s", "42s". */
    fun duration(r: TaskReceipt): String = BudgetText.duration(r.durationMs)

    /** "Locus asked it to finish 2 open items"; null when the completion check didn't fire. */
    fun completionCheckLabel(r: TaskReceipt): String? =
        r.completionCheck?.let { n -> "Locus asked it to finish $n open ${if (n == 1) "item" else "items"}" }

    /** The sum of [prices] (null: unknown), a floor when some are missing; null when none is known. */
    private fun costOf(prices: List<RequestCost?>): ReceiptCost? =
        if (prices.all { it == null }) null else ReceiptCost(
            prices.sumOf { it?.usd ?: 0.0 }, partial = prices.any { it == null || it.atLeast }, rough = prices.any { it?.rough == true },
            charged = ChargedPart.of(prices.count { it?.charged == true }, prices.size),
        )

    /** "≈$0.04", "≈$0.04+" when some prices were missing, "<$0.01", or "cost unknown"; null with no requests. */
    fun costLabel(r: TaskReceipt): String? {
        if (r.tokens.requests == 0) return null
        val c = r.cost ?: return "cost unknown"
        return HelperSpend.costLabel(c.usd, c.partial, c.charged)
    }

    /**
     * Each helper with its cost and model: "Researcher #1: ≈$0.01 on claude-haiku-5-5; Explorer #1 on gpt-5-mini" (no cost when no price is known).
     * A helper without a known price shows only its model. Null without helpers.
     */
    fun helpersLabel(r: TaskReceipt, separator: String = "; "): String? {
        if (r.helperRuns.isEmpty()) return r.helpers.takeIf { it.isNotEmpty() }?.joinToString(", ")
        return r.helperRuns.joinToString(separator) { h ->
            val cost = h.cost?.let { ": " + HelperSpend.costLabel(it.usd, it.partial, it.charged) }.orEmpty()
            h.label + cost + h.model?.let { " on " + ModelNames.short(it) }.orEmpty()
        }
    }

    /**
     * "tests passed", "build failed", "checks timed out", "tests passed, then files changed": the worst of
     * [TaskReceipt.checkEnds], so a failure that was fixed and run again isn't one; null when nothing was checked.
     */
    fun checksLabel(r: TaskReceipt): String? = worstEnd(r.checkEnds)?.let { (kind, state) ->
        val noun = when (kind) {
            Verification.Kind.TEST -> "tests"
            Verification.Kind.BUILD -> "build"
            else -> "checks"
        }
        when (state) {
            CheckState.FAILED -> "$noun failed"
            CheckState.TIMED_OUT -> "$noun timed out"
            CheckState.UNCLEAR -> "$noun finished"
            CheckState.OUTDATED -> "$noun passed, then files changed"
            CheckState.MAYBE_OUTDATED, CheckState.PASSED -> "$noun passed"
        }
    }

    /** "2 passed · 1 out of date · 1 failed · 1 timed out · 1 unclear". */
    fun checksDetail(r: TaskReceipt): String = listOfNotNull(
        r.checks.count { it.confirmed }.takeIf { it > 0 }?.let { "$it passed" },
        r.checks.count { it.outdated }.takeIf { it > 0 }?.let { "$it out of date" },
        r.checks.count { it.passed == true && it.uncertain }.takeIf { it > 0 }?.let { "$it unclear" },
        r.checks.count { it.passed == false }.takeIf { it > 0 }?.let { "$it failed" },
        r.checks.count { it.passed == null }.takeIf { it > 0 }?.let { "$it timed out" },
    ).joinToString(" · ")

    /**
     * "claude-opus-5-5 · gpt-5.2 (backup for claude-opus-5-5 (Anthropic)) · haiku (helper)": each model by its
     * [ModelNames.short] name, so an imported GGUF model reads "Qwen3.5 0.8B", not its `gguf:` id.
     */
    fun modelsLabel(r: TaskReceipt): String? = r.models.takeIf { it.isNotEmpty() }?.joinToString(" · ") { m ->
        ModelNames.short(m.name) + when (m.kind) {
            ReceiptModel.Kind.CHAT -> ""
            ReceiptModel.Kind.BACKUP -> " (backup for ${m.standingInFor})"
            ReceiptModel.Kind.HELPER -> " (helper)"
            ReceiptModel.Kind.REVIEWER -> " (reviewer)"
            ReceiptModel.Kind.SUMMARY -> " (summary)"
        }
    }

    /** "120k in · 8.2k out · 64% cached". */
    fun tokensLabel(r: TaskReceipt): String = listOfNotNull(
        "${RunBudget.compactTokens(r.tokens.input)} in",
        "${RunBudget.compactTokens(r.tokens.output)} out",
        r.tokens.cachedPercent?.let { "$it% cached" },
        r.tokens.estimated.takeIf { it > 0 }?.let { "about ${RunBudget.compactTokens(it)} estimated by Locus" },
    ).joinToString(" · ")

    /**
     * The receipt in one line, as the collapsed card shows it:
     * "Done · 4m 12s · 3 files · tests passed · 2 approvals · ≈$0.04".
     */
    fun summary(r: TaskReceipt): String = listOfNotNull(
        outcomeLabel(r),
        duration(r),
        r.files.takeIf { it > 0 }?.let { plural(it, "file") },
        checksLabel(r),
        workflowChecksLabel(r),
        r.approvals.asked.takeIf { it > 0 }?.let { plural(it, "approval") },
        r.approvals.blocked.takeIf { it > 0 }?.let { "$it blocked" },
        costLabel(r),
    ).joinToString(" · ")

    private fun costSource(cost: ReceiptCost): String = when (cost.charged) {
        ChargedPart.ALL -> "charged by OpenRouter"
        else -> (if (cost.partial) "at least; " else "") + (if (cost.rough) "rough " else "") + "estimate from models.dev prices" + if (cost.charged == ChargedPart.SOME) ", with what OpenRouter charged" else ""
    }

    /** For a scheduled run's notification, under its answer (which already says why it failed): the [summary]. */
    fun notificationLine(r: TaskReceipt): String = summary(r)

    /**
     * A short Markdown block for "Share chat": the one-line summary, then a line per field that has
     * something to say. Nothing here is a secret (no arguments, no results), and the export redacts
     * key shapes anyway.
     */
    fun exportText(r: TaskReceipt): String = buildString {
        append("_Task receipt: ").append(summary(r)).append("_\n")
        fun line(label: String, value: String?) {
            if (!value.isNullOrBlank()) append("- ").append(label).append(": ").append(value).append('\n')
        }
        if (r.detail != null && r.outcome != TaskOutcome.DONE) line("Outcome", outcomeLine(r))
        line("Steps", r.steps.takeIf { it > 0 }?.toString())
        line("Models", modelsLabel(r))
        if (r.tokens.requests > 0) line("Tokens", tokensLabel(r))
        line("Cost", costLabel(r)?.let { if (r.cost != null) "$it (${costSource(r.cost!!)})" else it })
        line("Files changed", r.files.takeIf { it > 0 }?.toString())
        line("Checks", checksDetail(r).ifEmpty { null })
        // What changed after a passing run, and what Locus can't see, as lines of the same item.
        append(StaleText.continuation(r))
        r.workflow?.let { w ->
            line("Workflow", w.name)
            w.checks.forEach { c -> line("Check “${c.check.label}”", (when (c.passed) { true -> "passed"; false -> "failed"; null -> "not checked" }) + " (${c.note})") }
        }
        line("Approvals", approvalsDetail(r))
        line("Completion check", completionCheckLabel(r))
        line("Outside content read", r.outsideContent.takeIf { it.isNotEmpty() }?.joinToString(", "))
        line("Helpers", helpersLabel(r))
    }.trimEnd()

    /** "3 asked · 2 you approved · 1 you declined · 1 blocked"; null when there were none. */
    fun approvalsDetail(r: TaskReceipt): String? {
        val a = r.approvals
        if (a.asked == 0 && a.blocked == 0) return null
        return listOfNotNull(
            "${a.asked} asked",
            a.approved.takeIf { it > 0 }?.let { "$it you approved" },
            a.declined.takeIf { it > 0 }?.let { "$it you declined" },
            a.blocked.takeIf { it > 0 }?.let { "$it blocked" },
        ).joinToString(" · ")
    }

    private fun plural(n: Int, word: String) = "$n $word${if (n == 1) "" else "s"}"

    /** What [ReceiptStaleness] reads beside the transcript: the tracked changes by turn, the chat's scope, and the turns with tracked rows. */
    internal class StaleInputs(
        val changes: Map<String, List<CodeChange>> = emptyMap(),
        val scope: StaleChecks.Scope = StaleChecks.Scope(),
        val trackedTurns: Set<String> = emptySet(),
    )
}
