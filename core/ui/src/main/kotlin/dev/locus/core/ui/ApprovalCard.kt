package dev.locus.core.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import dev.locus.core.agent.ApprovalAnswer
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.DenyReason
import dev.locus.core.agent.MemoryChange
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.ChoiceRow
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.KeyValueRow
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ProseField
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.directionShown
import dev.locus.core.designsystem.onContainer

/**
 * The one decision the user has to make right now, on the amber that only a waiting request has. The same card in the chat's
 * dock, on Home, and at the bottom of the full-screen browser, for the same request
 * ([dev.locus.core.data.agent.RunState.approvals]): answering in one resolves it everywhere.
 *
 * What is asked stands first, whole; then how long to allow it, where it may be remembered; then Deny and Allow
 * ([ApprovalFrame] keeps them in view where the height is limited). [onDetails] opens the call's details somewhere else (the
 * browser's sheet, over the page); left null, Details opens them inside the card.
 */
@Composable
fun ApprovalCard(
    request: ApprovalRequest,
    onAnswer: (String, Boolean) -> Unit,
    onRemember: (String, ApprovalAnswer) -> Unit,
    modifier: Modifier = Modifier,
    onDetails: (() -> Unit)? = null,
    /** Needs you (docs/design/needs-you.md): the line over the action instead of which helper asks ("Morning inbox proposes", the chat's name). */
    title: String? = null,
    /** Muted, under the action: when a proposal was made and until when it can run. */
    byline: String? = null,
    /** The answer buttons' labels instead of Allow and Deny (Approve and Decline for a proposal). */
    allowLabel: String? = null,
    denyLabel: String? = null,
    /** False for a card that can't be answered any more (an expired proposal): no answers, and a plain surface, since nothing waits. */
    answerable: Boolean = true,
    /** In a place of limited height: what is asked scrolls, the answers stay in view ([ApprovalFrame]). */
    pinned: Boolean = false,
    /** Several requests in a list are one surface: this card's place among them. */
    index: Int = 0,
    count: Int = 1,
    /** Beside Details: Needs you's Dismiss. */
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
    // One set of handlers for the buttons and TalkBack's actions on the title, so the two can't drift apart.
    val labels = (allowLabel ?: stringResource(R.string.ui_approval_allow)) to (denyLabel ?: stringResource(R.string.ui_approval_deny))
    val answer = { allowed: Boolean -> if (allowed) haptics.confirm() else haptics.reject(); onAnswer(request.key, allowed) }
    val rememberChoice = { a: ApprovalAnswer -> haptics.confirm(); onRemember(request.key, a) }
    val openReason = onDenyWithReason?.let { { reasonSheet = true } }
    val opensHere = showDetails && onDetails == null
    val toggleDetails = { onDetails?.invoke() ?: run { showDetails = !showDetails } }
    val inView = rememberAskedInView(request.key, pinned)
    val a11yActions = approvalCardCustomActions(
        ApprovalCardA11yActions(
            request, answerable, labels.first, labels.second, answer, rememberChoice, openReason, opensHere, toggleDetails,
            showRest = if (inView.whole) null else inView::showMore,
        ),
    )
    val detailsButton = @Composable {
        TextButton(onClick = toggleDetails, contentPadding = PaddingValues(horizontal = Spacing.sm)) {
            Text(stringResource(if (opensHere) R.string.ui_approval_hide_details else R.string.ui_approval_details))
        }
    }
    // At a large font Details stands with what is asked, so the answers under it leave the command its room.
    val detailsAbove = largeFont() && answerable
    ApprovalFrame(
        inView,
        modifier,
        tone = if (answerable) Tone.Caution else Tone.Neutral,
        pinned = pinned,
        index = index,
        count = count,
        details = if (detailsAbove || opensHere) {
            {
                if (detailsAbove) detailsButton()
                if (opensHere) ApprovalDetails(request, Modifier.padding(top = Spacing.sm))
            }
        } else {
            null
        },
        asked = {
            ApprovalBody(
                request,
                // A helper's request says which helper is asking.
                context = title ?: request.origin?.let { stringResource(R.string.ui_approval_origin_wants, it.label) },
                byline = byline,
                // The answers and Details as TalkBack actions on the header, the card's first stop (#689).
                actions = a11yActions,
                diffHighlighter = diffHighlighter,
                tone = if (answerable) Tone.Caution else Tone.Neutral,
            )
            // With notifications off, the next approval would go unnoticed while Locus is in the background.
            if (answerable) NotificationsOffLine(Modifier.padding(top = Spacing.xs))
        },
    ) {
        if (answerable) ApprovalAnswers(request, labels, inView, answer, rememberChoice, openReason)
        if (!detailsAbove || footer != null) {
            FlowRow(Modifier.fillMaxWidth().padding(top = Spacing.xs), horizontalArrangement = Arrangement.Center) {
                if (!detailsAbove) detailsButton()
                footer?.invoke()
            }
        }
    }
}

/**
 * How long to allow it, where it may be remembered ([allowChoices]; docs/design/remembered-approvals.md), then Deny (a long
 * press gives a reason) and Allow. Once is what every new request starts with, whatever was chosen on the last one. The line
 * over the choice names what would be allowed, in full before a wider one counts. Until all of what is asked has been in
 * view, Allow shows the rest of it instead.
 */
@Composable
private fun ApprovalAnswers(
    request: ApprovalRequest,
    labels: Pair<String, String>,
    asked: AskedInView,
    onAnswer: (Boolean) -> Unit,
    onRemember: (ApprovalAnswer) -> Unit,
    onDenyWithReason: (() -> Unit)?,
) {
    val choices = remember(request) { answerChoices(request) }
    var picked by remember(request.key) { mutableStateOf(ApprovalAnswer.ALLOW) }
    // One the request no longer offers is no choice.
    val chosen = picked.takeIf { it in choices } ?: ApprovalAnswer.ALLOW
    if (choices.size > 1) AllowFor(request, choices, chosen) { picked = it }
    val (allow, deny) = labels
    val main = when {
        !asked.whole -> ButtonSpec(stringResource(R.string.ui_approval_show_rest), asked::showMore)
        chosen == ApprovalAnswer.ALLOW -> ButtonSpec(allow, { onAnswer(true) })
        else -> ButtonSpec(if (chosen == ApprovalAnswer.ALLOW_ALWAYS) stringResource(R.string.ui_approval_allow_always) else allow, { onRemember(chosen) })
    }
    JoinedButtons(
        quiet = ButtonSpec(deny, { onAnswer(false) }, longClickLabel = onDenyWithReason?.let { stringResource(R.string.ui_approval_deny_reason) }, onLongClick = onDenyWithReason),
        main = main,
        modifier = Modifier.padding(top = Spacing.lg),
        mainWeight = if (largeFont()) 1f else ALLOW_WEIGHT,
        // Side by side at every size: neither answer is ever out of sight.
        stack = false,
    )
}

@Composable
private fun AllowFor(request: ApprovalRequest, choices: List<ApprovalAnswer>, chosen: ApprovalAnswer, onChoose: (ApprovalAnswer) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = Spacing.lg)) {
        Text(allowedLine(chosen, request), style = LocusType.label, color = Tone.Caution.onContainer())
        if (chosen == ApprovalAnswer.ALLOW_ALWAYS) SupportingText(alwaysReach(request), style = LocusType.rowSupporting)
        ChoiceRow(
            label = stringResource(R.string.ui_approval_allow_for),
            choices = choices.map { allowName(it) },
            selected = choices.indexOf(chosen),
            onSelect = { onChoose(choices[it]) },
            modifier = Modifier.padding(top = Spacing.sm),
            tone = Tone.Caution,
        )
    }
}

/** Allow against Deny: the wider one, with room for "Always allow". */
private const val ALLOW_WEIGHT = 1.6f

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
            ApprovalDetails(request, Modifier.padding(top = Spacing.sm))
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
