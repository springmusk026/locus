package dev.locus.core.ui

import dev.locus.core.designsystem.asString
import androidx.compose.ui.platform.LocalResources
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.OutlinedButton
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
import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.MemoryChange
import dev.locus.core.designsystem.AccentTile
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.KeyValueRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusSplitButton
import dev.locus.core.designsystem.SplitButtonItem
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SettingsLink
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.accentFor
import dev.locus.core.designsystem.codeSpans
import dev.locus.core.designsystem.localizedApprovalSummary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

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
    /** Needs you (docs/design/needs-you.md): the card's title instead of "Allow this action?" ("Morning inbox proposes"). */
    title: String? = null,
    /** One muted line under the title: which chat asks, or when a proposal was made and until when it can run. */
    byline: String? = null,
    /** The answer buttons' labels instead of Allow and Deny (Approve and Decline for a proposal). */
    allowLabel: String? = null,
    denyLabel: String? = null,
    /** False for a card that can't be answered any more (an expired proposal): no answer buttons, no "Don't ask again". */
    answerable: Boolean = true,
    /** The caution outline; off for a card that no longer needs the user. */
    outlined: Boolean = true,
    /** Scrolls the answer buttons into view when the card appears: in the chat's dock, not in a list the user scrolls. */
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
    if (reasonSheet && onDenyWithReason != null) {
        DenyReasonSheet(
            request,
            onDeny = { reason -> reasonSheet = false; haptics.reject(); onDenyWithReason(request.key, reason) },
            onDismiss = { reasonSheet = false },
        )
    }
    val caution = Locus.colors.caution
    val large = largeFont()
    // A command is shown on its own in the code font, so the summary's line doesn't say it again ("Run:" above it).
    val command = remember(request.argumentsJson) { approvalCommand(request.argumentsJson) }
    val summary = localizedApprovalSummary(request.summary, request.summaryText, request.reasonTexts).let { s -> command?.let { summaryWithoutCommand(s, it) } ?: s }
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
    LocusCard(modifier, outline = if (outlined) caution.copy(alpha = Emphasis.toneOutline) else null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // At a large font the text gets the tile's width: the address is what's being decided on.
            if (!large) {
                val (accent, icon) = accentFor(request.toolName)
                AccentTile(accent, icon, size = IconSize.tileSmall)
            }
            Column(Modifier.weight(1f).then(if (large) Modifier else Modifier.padding(start = Spacing.md))) {
                // A helper's request says which helper is asking.
                // The answers and Details as TalkBack actions on the title, the card's first stop (#689).
                Text(
                    title ?: request.origin?.let { stringResource(R.string.ui_approval_origin_wants, it.label) } ?: stringResource(R.string.ui_approval_title),
                    Modifier.semantics { customActions = a11yActions },
                    style = LocusType.cardTitle,
                )
                byline?.let { SupportingText(it, style = LocusType.rowSupporting, maxLines = 2) }
                // Whole at a large font: the address or command is what's being decided on.
                if (summary.isNotBlank()) SupportingText(summary, style = LocusType.rowSupporting, maxLines = if (large) Int.MAX_VALUE else 3)
                command?.let { ApprovalCommand(it, large) }
                // What the safety reviewer made of it, when it was asked: read whole, in the readable caution shade.
                request.reviewerNote?.let { note ->
                    Text(note, style = LocusType.supporting, color = Locus.colors.onCautionContainer, modifier = Modifier.padding(top = Spacing.xxs))
                }
                // The reviewer couldn't help: the Settings page that would fix it ("Choose one in Settings → Helper model & extras").
                request.reviewerFix?.let { fix -> SettingsLink(fix.destination, Modifier.padding(top = Spacing.xs), hint = fix.hint) }
            }
        }
        // With notifications off, the next approval would go unnoticed while Locus is in the background.
        if (answerable) NotificationsOffLine(Modifier.padding(top = Spacing.xs))
        // Exactly what the call writes or deletes, field by field (an event's title, time and guests); guests in caution.
        request.preview?.let { preview -> ApprovalPreviewRows(preview, diffHighlighter) }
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
                    bringIntoView = bringIntoView,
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
 * They scroll into view when the card appears in the dock and is taller than its room.
 */
@Composable
private fun ApprovalAnswers(
    request: ApprovalRequest,
    labels: Pair<String, String>,
    details: @Composable () -> Unit,
    onAnswer: (Boolean) -> Unit,
    onRemember: (ApprovalAnswer) -> Unit,
    onDenyWithReason: (() -> Unit)?,
    bringIntoView: Boolean,
) {
    val (allow, deny) = labels
    val answers = remember { BringIntoViewRequester() }
    LaunchedEffect(request.callId) { if (bringIntoView) answers.bringIntoView() }
    val items = allowChoices(request, answerable = true).map { choice -> SplitButtonItem(allowChoiceLabel(choice, request)) { onRemember(choice) } }
    val menuLabel = stringResource(R.string.ui_approval_more_choices)
    AnswersLayout(
        stack = largeFont(),
        modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm).bringIntoViewRequester(answers),
        details = details,
        deny = { DenyButton(onDeny = { onAnswer(false) }, onDenyWithReason = onDenyWithReason, label = deny) },
        allow = { LocusSplitButton(allow, { onAnswer(true) }, menuLabel, items = items) },
    )
}

/** A command the call runs, as sent: mono on the code surface, selectable; whole at a large font. */
@Composable
private fun ApprovalCommand(command: String, large: Boolean) {
    CodeSurface(Modifier.fillMaxWidth().padding(top = Spacing.xs)) {
        SelectionContainer {
            Text(
                command.trimEnd(),
                Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.xs),
                style = LocusType.code,
                maxLines = if (large) Int.MAX_VALUE else COMMAND_LINES,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** A long script shows its first lines on the card; Details has it whole. */
private const val COMMAND_LINES = 6

/**
 * The approval card's Details as a sheet, where the card sits over something the user is looking at (the
 * full-screen browser): what the call is, field by field, and its arguments as sent. Answering stays on
 * the card, so the sheet only informs.
 */
@Composable
fun ApprovalDetailsSheet(request: ApprovalRequest, onDismiss: () -> Unit, diffHighlighter: dev.locus.core.designsystem.DiffHighlighter? = null) {
    LocusSheet(title = stringResource(R.string.ui_approval_details), subtitle = localizedApprovalSummary(request.summary, request.summaryText, request.reasonTexts), onDismiss = onDismiss) {
        // The sheet gives its content the title's left edge already.
        Column(Modifier.fillMaxWidth().padding(bottom = Spacing.xl)) {
            request.origin?.let { SupportingText(stringResource(R.string.ui_approval_asked_by, it.label), modifier = Modifier.padding(bottom = Spacing.sm)) }
            request.preview?.let { preview -> ApprovalPreviewRows(preview, diffHighlighter) }
            request.reviewerNote?.let { note ->
                Text(note, style = LocusType.supporting, color = Locus.colors.onCautionContainer, modifier = Modifier.padding(vertical = Spacing.sm))
            }
            Column(Modifier.padding(top = Spacing.sm)) { ApprovalArguments(request) }
        }
    }
}

/**
 * Deny: a tap denies at once; with [onDenyWithReason], a long press opens the reason sheet (TalkBack
 * offers it as the button's long-press action). Drawn as Material's outlined button, which has no long
 * press of its own: the same shape, outline, colour, text style, padding and 48dp target.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun DenyButton(onDeny: () -> Unit, onDenyWithReason: (() -> Unit)?, modifier: Modifier = Modifier, label: String = stringResource(R.string.ui_approval_deny)) {
    if (onDenyWithReason == null) {
        OutlinedButton(onClick = onDeny, modifier = modifier) { Text(label) }
        return
    }
    val longLabel = stringResource(R.string.ui_approval_deny_reason)
    androidx.compose.material3.Surface(
        modifier = modifier.minimumInteractiveComponentSize(),
        shape = ButtonDefaults.outlinedShape,
        color = androidx.compose.ui.graphics.Color.Transparent,
        contentColor = ButtonDefaults.outlinedButtonColors().contentColor,
        border = ButtonDefaults.outlinedButtonBorder(enabled = true),
    ) {
        Row(
            Modifier
                .combinedClickable(role = Role.Button, onLongClickLabel = longLabel, onLongClick = onDenyWithReason, onClick = onDeny)
                .defaultMinSize(minWidth = ButtonDefaults.MinWidth, minHeight = ButtonDefaults.MinHeight)
                .padding(ButtonDefaults.ContentPadding),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ProvideTextStyle(LocusType.label) { Text(label) }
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
        KeyValueRow(stringResource(R.string.ui_approval_reason_denying), localizedApprovalSummary(request.summary, request.summaryText, request.reasonTexts), dense = true, valueMaxLines = 3)
        OutlinedTextField(
            value = reason,
            onValueChange = { reason = it.take(DenyReason.MAX_CHARS) },
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
            label = { Text(stringResource(R.string.ui_approval_reason_label)) },
            placeholder = { Text(stringResource(R.string.ui_approval_reason_placeholder)) },
            supportingText = { Text(stringResource(R.string.ui_approval_reason_count, reason.length, DenyReason.MAX_CHARS)) },
            minLines = 2,
            maxLines = 4,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        )
    }
}

/** The tool's name and its arguments, pretty-printed and selectable. */
@Composable
private fun ApprovalArguments(request: ApprovalRequest) {
    SupportingText(request.toolName, style = LocusType.chip)
    CodeSurface(Modifier.fillMaxWidth()) {
        SelectionContainer { Text(prettyJson(request.argumentsJson).take(3000), Modifier.padding(Spacing.sm), style = LocusType.code) }
    }
}

/** The approval card's field list ([dev.locus.core.agent.Tool.preview]): label and value, rows reaching other people in caution. */
@Composable
private fun ApprovalPreviewRows(preview: ApprovalPreview, diffHighlighter: dev.locus.core.designsystem.DiffHighlighter?) {
    // A memory write is shown in the app's language, with its note in full (docs/design/memory-approval.md).
    preview.memory?.let { change ->
        MemoryChangeRows(change)
        return
    }
    // A file tool's change, as the unified diff it would make (docs/design/change-tracking.md).
    preview.diff?.let { diff -> FileDiffRows(diff, highlighter = diffHighlighter) }
    if (preview.rows.isEmpty()) return
    val resources = LocalResources.current
    Column(Modifier.fillMaxWidth().padding(top = Spacing.sm)) {
        preview.rows.forEach { row ->
            // The tool's words (a label, "(no title)") in the app's language; the call's own values as they are.
            KeyValueRow(
                row.labelText?.asString(resources) ?: row.label,
                row.valueText?.asString(resources) ?: row.value,
                dense = true,
                tone = if (row.outward) Tone.Caution else null,
                valueMaxLines = 8,
            )
        }
    }
}

/**
 * A memory write ([MemoryChange]): which memory, the topic, whether it's new, replaces a note (caution) or
 * forgets one (critical), the index line every new chat reads, and the whole note, selectable. Approving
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
    val (kind, tone) = when (change.kind) {
        MemoryChange.Kind.NEW -> stringResource(R.string.ui_approval_memory_new) to null
        MemoryChange.Kind.REPLACE -> stringResource(R.string.ui_approval_memory_replace) to Tone.Caution
        MemoryChange.Kind.FORGET -> stringResource(R.string.ui_approval_memory_forget) to Tone.Critical
    }
    Column(Modifier.fillMaxWidth().padding(top = Spacing.sm)) {
        KeyValueRow(stringResource(R.string.ui_approval_memory_label), memory, dense = true)
        // The profile is one list, not a named note (docs/design/learning.md).
        if (!change.profile) KeyValueRow(stringResource(R.string.ui_approval_memory_topic), change.topic, dense = true)
        KeyValueRow(stringResource(R.string.ui_approval_memory_change), kind, dense = true, tone = tone)
        change.replacedSummary?.takeIf { it.isNotBlank() }?.let { KeyValueRow(stringResource(R.string.ui_approval_memory_replaces), it, dense = true) }
        if (change.summary.isNotBlank()) {
            KeyValueRow(stringResource(R.string.ui_approval_memory_summary), change.summary, dense = true, valueMaxLines = Int.MAX_VALUE)
        }
        SupportingText(stringResource(R.string.ui_approval_memory_note), modifier = Modifier.padding(top = Spacing.xs, bottom = Spacing.xxs))
        CodeSurface(Modifier.fillMaxWidth()) {
            SelectionContainer { Text(change.content, Modifier.padding(Spacing.sm), style = LocusType.rowSupporting) }
        }
    }
}

private val prettyPrinter = Json { prettyPrint = true }

private fun prettyJson(json: String): String =
    runCatching { prettyPrinter.encodeToString(JsonObject.serializer(), Json.parseToJsonElement(json) as JsonObject) }.getOrDefault(json)
