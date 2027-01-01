package dev.locus.feature.chat

import androidx.compose.runtime.remember
import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import dev.locus.core.agent.TaskReceipts
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.KeyValueRow
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.compactCount
import dev.locus.core.designsystem.isLargeFont
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.color
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.ChargedPart
import dev.locus.core.model.CheckEnd
import dev.locus.core.model.CheckState
import dev.locus.core.model.ReceiptApprovals
import dev.locus.core.model.TaskActivityFilter
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskReceipt
import dev.locus.core.ui.UsageLink
import dev.locus.core.ui.UsageTarget

/** Where a receipt's links go; supplied by the chat screen. */
class ReceiptActions(
    /** Scrolls the chat to the card with this key (the changes card, a verification card). */
    val showCard: (key: String) -> Unit = {},
    /** Opens Activity on this task's matching entries. */
    val openActivity: (TaskActivityFilter) -> Unit = {},
    /** Drafts a workflow from this task (its id) for review; null where that isn't offered. */
    val saveWorkflow: ((taskId: String) -> Unit)? = null,
    /** Usage & limits at the chat's provider, under what the task cost; null where there is no provider to show. */
    val usage: UsageTarget? = null,
)

/**
 * The tone of a receipt's outcome: done is calm, a failure is critical, anything cut short asks for a look. A task that
 * paused for an approval is calm too, unless that approval still waits ([TaskReceipt.waiting], the overload below).
 */
internal fun receiptTone(outcome: TaskOutcome): Tone = when (outcome) {
    TaskOutcome.DONE -> Tone.Live
    TaskOutcome.FAILED -> Tone.Critical
    TaskOutcome.STOPPED, TaskOutcome.PARKED -> Tone.Neutral
    TaskOutcome.BUDGET, TaskOutcome.REFUSED, TaskOutcome.STEP_LIMIT, TaskOutcome.INTERRUPTED, TaskOutcome.TOOL_LOOP -> Tone.Caution
}

/** [r]'s outcome tone; caution while its approval still waits for the user. */
internal fun receiptTone(r: TaskReceipt): Tone = if (r.waiting) Tone.Caution else receiptTone(r.outcome)

/**
 * A result's tone: its outcome's, except that a task which finished reads as its checks ended ([checksTone]): done with
 * failed tests isn't done well. A workflow's own check that failed counts like a failed test. [untested]: code changed and
 * nothing checked it.
 */
internal fun receiptLineTone(r: TaskReceipt, untested: Boolean = false): Tone = when {
    r.outcome != TaskOutcome.DONE -> receiptTone(r)
    r.workflow?.checks?.any { it.passed == false } == true -> Tone.Critical
    else -> checksTone(r.checkEnds, unsure = r.checksUnknown || untested)
}

/**
 * The colour of a finished run by how its [checks] ended: red has failed, amber needs a look (timed out, unclear, files
 * changed after), green is done. None while something isn't known: [unsure], or a pass that a later command may have undone.
 */
internal fun checksTone(checks: List<CheckEnd>, unsure: Boolean): Tone = when (checks.firstOrNull()?.state) {
    CheckState.FAILED -> Tone.Critical
    CheckState.TIMED_OUT, CheckState.UNCLEAR, CheckState.OUTDATED -> Tone.Caution
    CheckState.MAYBE_OUTDATED -> Tone.Neutral
    CheckState.PASSED, null -> if (unsure) Tone.Neutral else Tone.Live
}

/**
 * The receipt's Outcome row, with a provider's raw failure ("HTTP 529: Overloaded") said in words. The
 * outcome's label is [TaskReceipts.outcomeLabel]'s in the user's language; the reason is the run's own (stored) words.
 */
internal fun receiptOutcomeText(resources: Resources, r: TaskReceipt): String {
    val detail = r.detail?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
    return if (r.outcome == TaskOutcome.FAILED && detail != null) {
        resources.getString(R.string.chat_receipt_outcome_failed, receiptOutcomeLabel(resources, r), providerFailureInWords(resources, detail).removeSuffix("."))
    } else {
        receiptOutcomeLine(resources, r)
    }
}

/**
 * [amount] with where [cost] comes from, and that it's a floor when a part has no price, else that it's rough when some
 * requests ran at other rates ([dev.locus.core.model.RequestCost]).
 */
internal fun costText(resources: Resources, cost: dev.locus.core.model.ReceiptCost?, amount: String): String {
    var text = resources.getString(costTextRes(cost), amount)
    if (cost?.charged == ChargedPart.SOME) text = resources.getString(R.string.chat_receipt_cost_part_charged, text)
    return when {
        cost?.partial == true -> resources.getString(R.string.chat_receipt_cost_at_least, text)
        cost?.rough == true -> resources.getString(R.string.chat_receipt_cost_rough, text)
        else -> text
    }
}

/** The wording of a cost: Gemini 4's cache writes are Locus's estimate, since Google doesn't report them (core/llm GeminiCacheWrites). */
private fun costTextRes(cost: dev.locus.core.model.ReceiptCost?): Int = when {
    cost == null -> R.string.chat_receipt_cost_unknown
    cost.charged == ChargedPart.ALL -> R.string.chat_receipt_cost_charged
    cost.writesEstimated -> R.string.chat_receipt_cost_estimate_gemini
    else -> R.string.chat_receipt_cost_estimate
}

/**
 * A receipt in a shared chat ([TaskReceipts.exportText] in the user's language): the one-line summary,
 * then a line for each row of [ReceiptSheet] that has something to say. No arguments or results.
 */
internal fun receiptExportText(resources: Resources, r: TaskReceipt): String = buildString {
    append('_').append(resources.getString(R.string.chat_export_receipt, receiptSummary(resources, r))).append("_\n")
    fun labelled(label: String, value: String?) {
        if (!value.isNullOrBlank()) append("- ").append(resources.getString(R.string.chat_export_field, label, value)).append('\n')
    }
    fun line(label: Int, value: String?) = labelled(resources.getString(label), value)
    if (r.detail != null && r.outcome != TaskOutcome.DONE) line(R.string.chat_receipt_outcome, receiptOutcomeText(resources, r))
    line(R.string.chat_receipt_time, durationInWords(resources, r.durationMs) + if (r.steps > 0) " · " + resources.getQuantityString(R.plurals.chat_receipt_steps, r.steps, r.steps) else "")
    line(R.string.chat_receipt_models, receiptModels(resources, r))
    if (r.tokens.requests > 0) line(R.string.chat_receipt_tokens, receiptTokens(resources, r))
    line(R.string.chat_receipt_cost, receiptCost(resources, r)?.let { costText(resources, r.cost, it) })
    line(R.string.chat_receipt_plan, receiptPlan(resources, r))
    line(R.string.chat_receipt_plan_total, receiptPlanTotal(resources, r)?.let { costText(resources, TaskReceipts.withPlanCost(r), it) })
    if (r.files > 0) line(R.string.chat_receipt_files, resources.getQuantityString(R.plurals.chat_receipt_files_changed, r.files, r.files))
    if (r.checks.isNotEmpty()) line(R.string.chat_receipt_checks, receiptChecksDetail(resources, r))
    // What changed after a passing run, and what Locus can't see, carry on the Checks item.
    append(receiptCheckLines(resources, r).joinToString("") { "  $it\n" })
    line(R.string.chat_receipt_approvals, approvalLinks(resources, r).joinToString(" · ") { it.text }.ifEmpty { null })
    if (r.tainted) {
        line(R.string.chat_receipt_outside, receiptOutside(resources, r) + if (r.taintedFromStart) " · " + resources.getString(R.string.chat_receipt_outside_earlier) else "")
    }
    line(R.string.chat_receipt_helpers, receiptHelpers(resources, r))
    line(R.string.chat_receipt_completion, receiptCompletionCheck(resources, r))
    r.workflow?.let { w ->
        line(R.string.chat_receipt_workflow, w.name)
        w.checks.forEach { c ->
            val mark = resources.getString(when (c.passed) { true -> R.string.chat_receipt_passed; false -> R.string.chat_receipt_failed; null -> R.string.chat_receipt_not_checked })
            labelled(c.check.label, "$mark · ${c.note}")
        }
    }
}.trimEnd()

/**
 * A provider's failure in words, with what to do: the status codes people meet most, else the message
 * without ids. The codes are looked for in the provider's own (English) message.
 */
internal fun providerFailureInWords(resources: Resources, message: String): String = when {
    Regex("""\bHTTP 529\b|\boverloaded\b""", RegexOption.IGNORE_CASE).containsMatchIn(message) ->
        resources.getString(R.string.chat_receipt_failure_overloaded)
    Regex("""\bHTTP 429\b""").containsMatchIn(message) && !message.contains("quota", ignoreCase = true) ->
        resources.getString(R.string.chat_receipt_failure_rate_limit)
    else -> failureMessageInWords(resources, message)
}

/** One approval line of a receipt: what it says, and the Activity entries it opens. */
internal data class ApprovalLink(val text: String, val filter: TaskActivityFilter)

/** "3 asked", "2 you approved", "1 you declined", "1 blocked", each opening its entries in Activity; only those above zero. */
internal fun approvalLinks(resources: Resources, r: TaskReceipt): List<ApprovalLink> {
    fun link(n: Int, @PluralsRes text: Int, @StringRes label: Int, decisions: Set<ApprovalDecision>) =
        if (n > 0) {
            ApprovalLink(
                resources.getQuantityString(text, n, n),
                TaskActivityFilter(r.conversationId, r.startedAt, r.endedAt, decisions, resources.getString(label)),
            )
        } else {
            null
        }
    val a = r.approvals
    return listOfNotNull(
        link(a.asked, R.plurals.chat_receipt_approvals_asked, R.string.chat_receipt_filter_asked, ReceiptApprovals.ASKED),
        link(a.approved, R.plurals.chat_receipt_approvals_approved, R.string.chat_receipt_filter_approved, ReceiptApprovals.APPROVED),
        link(a.declined, R.plurals.chat_receipt_approvals_declined, R.string.chat_receipt_filter_declined, ReceiptApprovals.DECLINED),
        link(a.blocked, R.plurals.chat_receipt_approvals_blocked, R.string.chat_receipt_filter_blocked, ReceiptApprovals.BLOCKED),
    )
}

/**
 * A reply's footer: one quiet fact beside its actions, never a row of figures. For the task the reply
 * finished ([receipt]): its cost when the price is known, else how long it took ("cost unknown" is never a
 * fact). Without one, an on-device reply's speed, else what the turn used in tokens. Null when there is
 * nothing to say. The rest (tokens in and out, the cache, time, speed) is in the details sheet the fact
 * opens ([replyDetails], [ReceiptSheet]).
 */
internal fun replyFact(resources: Resources, usage: TurnUsage?, speed: dev.locus.core.ondevice.TurnSpeed?, receipt: TaskReceipt?): String? {
    val cost = receipt?.cost?.takeIf { receipt.tokens.requests > 0 }
    val decode = speed?.decodePerSecond
    return when {
        cost != null -> costAmount(resources, cost)
        receipt != null -> durationInWords(resources, receipt.durationMs)
        decode != null -> dev.locus.core.ondevice.OnDeviceFormat.rate(decode, estimate = !speed.measured)
        usage != null -> resources.getString(R.string.chat_budget_tokens_count, compactCount(resources, usage.input + usage.output))
        else -> null
    }
}

/**
 * What the reply's footer leaves out, as label and value rows for its details sheet: this turn's tokens in
 * (the last request's prompt, with the share from cache) and out, and an on-device reply's speed.
 */
internal fun replyDetails(resources: Resources, usage: TurnUsage?, speed: dev.locus.core.ondevice.TurnSpeed?): List<Pair<String, String>> = buildList {
    usage?.let { u ->
        val cached = u.takeIf { it.cacheRead > 0 && it.input > 0 }?.let { it.cacheRead * 100 / it.input }?.let { resources.getString(R.string.chat_tokens_from_cache, it.toInt()) }
        add(resources.getString(R.string.chat_tokens_in) to listOfNotNull(compactCount(resources, u.lastInput.toLong()), cached).joinToString(" · "))
        add(resources.getString(R.string.chat_tokens_out) to compactCount(resources, u.output))
    }
    speed?.let { speedLine(resources, it) }?.let { add(resources.getString(R.string.chat_reply_speed) to it) }
}

/** A reply's details when it finished no task (so it has no receipt): its [rows] from [replyDetails]. */
@Composable
internal fun ReplyDetailsSheet(rows: List<Pair<String, String>>, onDismiss: () -> Unit) {
    LocusSheet(title = stringResource(R.string.chat_screen_details), onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth()) {
            rows.forEach { (label, value) -> Field(label, value) }
        }
    }
}

/**
 * What a run made and how it went, in Locus's chat: [item]'s result over the turn's changed [files] ([ChangesCard]), a
 * surface of its own when it only ran checks, and one quiet line for a run that made nothing and didn't simply finish with
 * a reply (failed, stopped, paused). [item] is null while the run goes on: the files stand there alone, in this same part,
 * so what's open stays open when it ends. A tap opens its receipt. [settled]: nothing in the chat runs or asks now.
 */
@Composable
internal fun RunResultItem(item: ChatItem.Receipt?, actions: ReceiptActions, settled: Boolean, files: ChatItem.Changes? = null, changes: ChangeActions = ChangeActions()) {
    var open by rememberSaveable(files?.key ?: item?.key) { mutableStateOf(false) }
    val head = item?.let { resultHead(it, loud = files != null || it.asResult, settled) { open = true } }
    if (files != null) ChangesCard(files, changes, head = head) else head?.let { ResultRow(it, loud = item.asResult) }
    if (item != null) SheetWhen(open) { ReceiptSheet(item.receipt, actions, onDismiss = { open = false }) }
}

@Composable
private fun resultHead(item: ChatItem.Receipt, loud: Boolean, settled: Boolean, onOpen: () -> Unit): ResultHead {
    val resources = LocalResources.current
    val result = remember(item, loud, resources) {
        val r = runResult(resources, item)
        // The quiet line says it all at once, its approvals too.
        if (loud) r else r.copy(title = receiptSummary(resources, item.receipt), detail = "")
    }
    return ResultHead(result, stringResource(R.string.chat_receipt_task, result.line), filled = fillsResult(item.receipt.outcome, item.current, settled), onOpen)
}

/**
 * A task's receipt in full: outcome, time and steps, models, tokens, cost, files, checks, approvals,
 * outside content, helpers and workflow checks. Files and checks close the sheet and scroll to their
 * cards; each approval count opens the matching Activity entries.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReceiptSheet(
    r: TaskReceipt,
    actions: ReceiptActions,
    onDismiss: () -> Unit,
    /** Rows about the reply that ended the task, which the receipt doesn't hold (an on-device reply's speed). */
    reply: List<Pair<String, String>> = emptyList(),
) {
    val resources = LocalResources.current
    val tone = receiptTone(r)
    val item = ChatItem.Receipt("receipt:${r.taskId}", r)
    LocusSheet(title = stringResource(R.string.chat_receipt_title), subtitle = receiptSummary(resources, r), onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth()) {
                Field(stringResource(R.string.chat_receipt_outcome), receiptOutcomeText(resources, r), color = if (tone == Tone.Neutral) null else tone)
                Field(stringResource(R.string.chat_receipt_time), durationInWords(resources, r.durationMs) + if (r.steps > 0) " · " + pluralStringResource(R.plurals.chat_receipt_steps, r.steps, r.steps) else "")
                receiptModels(resources, r)?.let { Field(stringResource(R.string.chat_receipt_models), it) }
                if (r.tokens.requests > 0) Field(stringResource(R.string.chat_receipt_tokens), receiptTokens(resources, r))
                reply.forEach { (label, value) -> Field(label, value) }
                receiptCost(resources, r)?.let { cost ->
                    Field(stringResource(R.string.chat_receipt_cost), costText(resources, r.cost, cost))
                }
                // A task that carried out an approved plan: what planning cost, on its model, and both together (docs/design/plan-run.md).
                receiptPlan(resources, r)?.let { Field(stringResource(R.string.chat_receipt_plan), it) }
                receiptPlanTotal(resources, r)?.let { Field(stringResource(R.string.chat_receipt_plan_total), costText(resources, TaskReceipts.withPlanCost(r), it)) }
                if (r.files > 0) {
                    Field(stringResource(R.string.chat_receipt_files), pluralStringResource(R.plurals.chat_receipt_files_changed, r.files, r.files), onClick = item.changesKey?.let { key -> { onDismiss(); actions.showCard(key) } })
                }
                if (r.checks.isNotEmpty()) {
                    Field(
                        // The counts, then what changed after a passing run and what Locus can't see, a line each.
                        stringResource(R.string.chat_receipt_checks), receiptChecksText(resources, r),
                        color = receiptChecksTone(r),
                        onClick = item.checkKey?.let { key -> { onDismiss(); actions.showCard(key) } },
                    )
                }
                val links = approvalLinks(resources, r)
                if (links.isNotEmpty()) {
                    FieldRow(stringResource(R.string.chat_receipt_approvals)) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xs), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                            links.forEach { link -> LinkChip(link.text) { actions.openActivity(link.filter) } }
                        }
                    }
                }
                if (r.tainted) {
                    Field(
                        stringResource(R.string.chat_receipt_outside),
                        receiptOutside(resources, r) + if (r.taintedFromStart) " · " + stringResource(R.string.chat_receipt_outside_earlier) else "",
                        color = Tone.Caution,
                    )
                }
                // One helper a line: its model and what it cost.
                receiptHelpers(resources, r, separator = "\n")?.let { Field(stringResource(R.string.chat_receipt_helpers), it) }
                receiptCompletionCheck(resources, r)?.let { Field(stringResource(R.string.chat_receipt_completion), it) }
                r.workflow?.let { w ->
                    Field(stringResource(R.string.chat_receipt_workflow), w.name)
                    w.checks.forEach { c ->
                        val mark = stringResource(when (c.passed) { true -> R.string.chat_receipt_passed; false -> R.string.chat_receipt_failed; null -> R.string.chat_receipt_not_checked })
                        Field(
                            c.check.label, "$mark · ${c.note}",
                            color = when (c.passed) { true -> Tone.Live; false -> Tone.Critical; null -> Tone.Caution },
                        )
                    }
                }
                actions.usage?.takeIf { it.providerId != null }?.let { UsageLink(it, beforeOpen = onDismiss) }
                actions.saveWorkflow?.takeIf { r.outcome == TaskOutcome.DONE }?.let { save ->
                    androidx.compose.material3.TextButton(onClick = { onDismiss(); save(r.taskId) }, modifier = Modifier.padding(horizontal = Spacing.xs)) {
                        Icon(LocusIcons.Play, contentDescription = null, modifier = Modifier.size(IconSize.small))
                        Text(stringResource(if (r.workflow != null) R.string.chat_receipt_save_new_workflow else R.string.chat_receipt_save_workflow), Modifier.padding(start = Spacing.xs))
                    }
                }
        }
    }
}

/** A label and its value; tappable (with a chevron) when it links somewhere. */
@Composable
private fun Field(label: String, value: String, color: Tone? = null, onClick: (() -> Unit)? = null) {
    // Values read whole: an outcome or a list of sources is cut nowhere.
    KeyValueRow(label, value, tone = color, dense = true, onClick = onClick, valueMaxLines = Int.MAX_VALUE)
}

@Composable
private fun FieldRow(label: String, onClick: (() -> Unit)? = null, content: @Composable () -> Unit) {
    // Beside the chips a long label was broken inside a word at a large font; the other rows have theirs on top there too.
    val above = isLargeFont()
    Column(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(vertical = Spacing.xs),
    ) {
        if (above) SupportingText(label)
        Row {
            // The same columns as a dense KeyValueRow, and on the first chip's baseline.
            if (!above) SupportingText(label, Modifier.weight(0.32f).padding(end = Spacing.sm).alignByBaseline(), maxLines = 2)
            Column(Modifier.weight(0.68f).alignByBaseline()) { content() }
        }
    }
}

/** A small tappable count, in the brand colour, that opens Activity. */
@Composable
private fun LinkChip(text: String, onClick: () -> Unit) {
    LocusChip(text, tone = Tone.Brand, onClick = onClick, contentDescription = stringResource(R.string.chat_receipt_link_description, text))
}
