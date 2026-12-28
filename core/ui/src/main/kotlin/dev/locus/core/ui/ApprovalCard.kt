package dev.locus.core.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.text.KeyboardOptions
import dev.locus.core.designsystem.ProseField
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardCapitalization
import dev.locus.core.agent.DenyReason
import dev.locus.core.designsystem.ConfirmSheet
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.ApprovalAnswer
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.MemoryChange
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.KeyValueRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusSplitButton
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SplitButtonItem
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.codeSpans
import dev.locus.core.designsystem.directionShown

/**
 * The one decision the user has to make right now; caution-toned so it can't be missed. Shown above the
 * chat's composer and at the bottom of the full-screen browser, for the same request
 * ([dev.locus.core.data.agent.RunState.approvals]): answering in either resolves it everywhere.
 *
 * [onDetails] opens the call's arguments somewhere else (the browser's sheet, over the page); left null,
 * Details expands them inside the card, as in the chat.
 */
@Composable
fun ApprovalCard(
    request: ApprovalRequest,
    onAnswer: (String, Boolean) -> Unit,
    onRemember: (String, ApprovalAnswer) -> Unit,
    modifier: Modifier = Modifier,
    onDetails: (() -> Unit)? = null,
    /** Needs you (docs/design/needs-you.md): the line over the action instead of which helper asks ("Morning inbox proposes"). */
    title: String? = null,
    /** Muted, under the action: which chat asks, or when a proposal was made and until when it can run. */
    byline: String? = null,
    /** The answer buttons' labels instead of Allow and Deny (Approve and Decline for a proposal). */
    allowLabel: String? = null,
    denyLabel: String? = null,
    /** False for a card that can't be answered any more (an expired proposal): no answer buttons, no "Don't ask again". */
    answerable: Boolean = true,
    /** The caution outline; off for a card that no longer needs the user. */
    outlined: Boolean = true,
    /** Scrolls the card's start into view when it appears, so it's read from the action on: in the chat's dock, not in a list the user scrolls. */
    bringIntoView: Boolean = true,
    /** Under the answers, or in their place on a card that can't be answered: Needs you's Dismiss. */
    footer: (@Composable () -> Unit)? = null,
    /**
     * Deny with a short reason the agent reads ("Don't email them, use Slack"): a long press on Deny opens
     * [DenyReasonSheet] (TalkBack offers it as Deny's long-press action). Null: plain Deny only.
     */
    onDenyWithReason: ((String, String) -> Unit)? = null,
    /** Colours an edit's diff by the file's language (the chat's code highlighter); null shows it plain. */
    diffHighlighter: dev.locus.core.designsystem.DiffHighlighter? = null,
) {
    var showDetails by remember(request.key) { mutableStateOf(false) }
    var reasonSheet by remember(request.key) { mutableStateOf(false) }
    // Allow confirms and Deny rejects (docs/design/design-system.md, "Haptics").
    val haptics = dev.locus.core.designsystem.rememberLocusHaptics()
    // Keyed: a sheet on its way out goes with its request, so it can never answer the next one.
    key(request.key) {
        SheetFor(onDenyWithReason?.takeIf { reasonSheet }) { deny ->
            DenyReasonSheet(
                request,
                onDeny = { reason -> reasonSheet = false; haptics.reject(); deny(request.key, reason) },
                onDismiss = { reasonSheet = false },
            )
        }
    }
    val caution = Locus.colors.caution
    // One set of handlers for the buttons and TalkBack's actions on the title, so the two can't drift apart.
    val labels = (allowLabel ?: stringResource(R.string.ui_approval_allow)) to (denyLabel ?: stringResource(R.string.ui_approval_deny))
    val answer = { allowed: Boolean -> if (allowed) haptics.confirm() else haptics.reject(); onAnswer(request.key, allowed) }
    val rememberChoice = { a: ApprovalAnswer -> haptics.confirm(); onRemember(request.key, a) }
    val openReason = onDenyWithReason?.let { { reasonSheet = true } }
    val toggleDetails = { onDetails?.invoke() ?: run { showDetails = !showDetails } }
    val a11yActions = approvalCardCustomActions(
        ApprovalCardA11yActions(request, answerable, labels.first, labels.second, answer, rememberChoice, openReason, showDetails && onDetails == null, toggleDetails),
    )
    // The caution outline marks it; no glow, which would be decoration on top.
    val card = remember { BringIntoViewRequester() }
    LaunchedEffect(request.callId) { if (bringIntoView) card.bringStartIntoView() }
    LocusCard(modifier.bringIntoViewRequester(card), outline = if (outlined) caution.copy(alpha = Emphasis.toneOutline) else null) {
        // The answers and Details as TalkBack actions on the header, the card's first stop (#689).
        ApprovalBody(
            request,
            // A helper's request says which helper is asking.
            context = title ?: request.origin?.let { stringResource(R.string.ui_approval_origin_wants, it.label) },
            byline = byline,
            actions = a11yActions,
            diffHighlighter = diffHighlighter,
        )
        // With notifications off, the next approval would go unnoticed while Locus is in the background.
        if (answerable) NotificationsOffLine(Modifier.padding(top = Spacing.xs))
        if (onDetails == null) {
            AnimatedVisibility(showDetails) {
                Column(Modifier.padding(top = Spacing.sm)) { ApprovalArguments(request) }
            }
        }
        val details = @Composable {
            TextButton(onClick = toggleDetails, contentPadding = PaddingValues(horizontal = Spacing.sm)) {
                Text(stringResource(if (showDetails && onDetails == null) R.string.ui_approval_hide_details else R.string.ui_approval_details))
            }
        }
        if (!answerable) {
            Row(Modifier.fillMaxWidth().padding(top = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                details()
                Box(Modifier.weight(1f))
                footer?.invoke()
            }
        } else {
            // A new request starts with its menu closed: one left open must not offer the next call's "Always allow".
            key(request.key) {
                ApprovalAnswers(
                    request,
                    labels = labels,
                    details = details,
                    onAnswer = answer,
                    onRemember = rememberChoice,
                    onDenyWithReason = openReason,
                )
            }
            footer?.invoke()
        }
        // Where nothing can be remembered, one line says why, so a missing "Allow in this chat" isn't a mystery.
        if (request.remember == null) {
            request.rememberNote?.let { note ->
                // Locus's own words, with `python3` and the like in the code font.
                SupportingText(codeSpans(note), modifier = Modifier.padding(start = Spacing.sm, top = Spacing.xs))
            }
        }
    }
}

/**
 * The card's answers: Details, Deny (outlined; a long press gives a reason) and `Allow | ▾`, whose menu holds what may
 * be remembered ([allowChoices]: this chat, always, the site for the rest of the task; docs/design/remembered-approvals.md).
 * In a row when they fit; stacked full width otherwise ([AnswersLayout]).
 */
@Composable
private fun ApprovalAnswers(
    request: ApprovalRequest,
    labels: Pair<String, String>,
    details: @Composable () -> Unit,
    onAnswer: (Boolean) -> Unit,
    onRemember: (ApprovalAnswer) -> Unit,
    onDenyWithReason: (() -> Unit)?,
) {
    val (allow, deny) = labels
    val items = allowChoices(request, answerable = true).map { choice -> SplitButtonItem(allowChoiceLabel(choice, request)) { onRemember(choice) } }
    val menuLabel = stringResource(R.string.ui_approval_more_choices)
    AnswersLayout(
        modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm),
        details = details,
        deny = { DenyButton(onDeny = { onAnswer(false) }, onDenyWithReason = onDenyWithReason, label = deny) },
        allow = { LocusSplitButton(allow, { onAnswer(true) }, menuLabel, items = items) },
    )
}

/**
 * The approval card's Details as a sheet, where the card sits over something the user is looking at (the
 * full-screen browser): what the call is, field by field, and its arguments as sent. Answering stays on
 * the card, so the sheet only informs.
 */
@Composable
fun ApprovalDetailsSheet(request: ApprovalRequest, onDismiss: () -> Unit, diffHighlighter: dev.locus.core.designsystem.DiffHighlighter? = null) {
    LocusSheet(title = stringResource(R.string.ui_approval_details), onDismiss = onDismiss) {
        // The sheet gives its content the title's left edge already.
        Column(Modifier.fillMaxWidth().padding(bottom = Spacing.xl)) {
            ApprovalBody(request, context = request.origin?.let { stringResource(R.string.ui_approval_asked_by, it.label) }, diffHighlighter = diffHighlighter)
            Column(Modifier.padding(top = Spacing.sm)) { ApprovalArguments(request) }
        }
    }
}

/**
 * Deny, with a short reason the agent reads in the call's result ("Don't email them, use Slack"). One
 * field, capped at [DenyReason.MAX_CHARS]; Deny stays off until something is typed (plain Deny is on
 * the card). Closing the sheet leaves the card waiting.
 */
@Composable
fun DenyReasonSheet(request: ApprovalRequest, onDeny: (String) -> Unit, onDismiss: () -> Unit, initial: String = "") {
    var reason by androidx.compose.runtime.saveable.rememberSaveable(request.callId) { mutableStateOf(initial.take(DenyReason.MAX_CHARS)) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    ConfirmSheet(
        title = stringResource(R.string.ui_approval_reason_title),
        message = stringResource(R.string.ui_approval_reason_message),
        confirmLabel = stringResource(R.string.ui_approval_deny),
        confirmEnabled = reason.isNotBlank(),
        onConfirm = { if (reason.isNotBlank()) onDeny(reason.trim()) },
        onDismiss = onDismiss,
    ) {
        // What is being denied, as the card says it.
        ApprovalBody(request, context = stringResource(R.string.ui_approval_reason_denying))
        ProseField(
            value = reason,
            onValueChange = { reason = it.take(DenyReason.MAX_CHARS) },
            modifier = Modifier.focusRequester(focus),
            label = stringResource(R.string.ui_approval_reason_label),
            placeholder = stringResource(R.string.ui_approval_reason_placeholder),
            supportingText = stringResource(R.string.ui_approval_reason_count, reason.length, DenyReason.MAX_CHARS),
            minLines = 2,
            maxLines = 4,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        )
    }
}

/**
 * A memory write ([MemoryChange]) under a title that names its topic: which memory, the note it replaces
 * (caution), the index line every new chat reads, and the whole note, selectable. Approving
 * saves exactly this; the card can't edit it (an approval answers yes or no to the call as the model made it).
 */
@Composable
fun MemoryChangeRows(change: MemoryChange) {
    val projectName = change.projectName
    val memory = when {
        change.profile -> stringResource(R.string.ui_approval_memory_profile)
        change.projectId == null -> stringResource(R.string.ui_approval_memory_general)
        projectName.isNullOrBlank() -> stringResource(R.string.ui_approval_memory_this_project)
        else -> stringResource(R.string.ui_approval_memory_project, projectName)
    }
    Column(Modifier.fillMaxWidth().padding(top = Spacing.sm)) {
        KeyValueRow(stringResource(R.string.ui_approval_memory_label), memory, dense = true, valueMaxLines = Int.MAX_VALUE)
        // The card's title says what happens to which topic; only a note already saved under it needs a word.
        if (change.kind == MemoryChange.Kind.REPLACE) {
            val replaced = change.replacedSummary.orEmpty()
            if (replaced.isBlank()) {
                KeyValueRow(stringResource(R.string.ui_approval_memory_change), stringResource(R.string.ui_approval_memory_replace), dense = true, tone = Tone.Caution, valueMaxLines = Int.MAX_VALUE)
            } else {
                KeyValueRow(stringResource(R.string.ui_approval_memory_replaces), directionShown(replaced), dense = true, tone = Tone.Caution, valueMaxLines = Int.MAX_VALUE)
            }
        }
        if (change.summary.isNotBlank()) {
            KeyValueRow(stringResource(R.string.ui_approval_memory_summary), directionShown(change.summary), dense = true, valueMaxLines = Int.MAX_VALUE)
        }
        SupportingText(stringResource(R.string.ui_approval_memory_note), modifier = Modifier.padding(top = Spacing.xs, bottom = Spacing.xxs))
        CodeSurface(Modifier.fillMaxWidth()) {
            NoteText(directionShown(change.content), Modifier.padding(Spacing.sm))
        }
    }
}
