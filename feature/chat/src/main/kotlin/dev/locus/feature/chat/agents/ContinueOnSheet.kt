package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.acp.AgentMoves
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.MachineAgentState
import dev.locus.core.data.acp.MoveFiles
import dev.locus.core.data.acp.MovePlan
import dev.locus.core.data.acp.MoveRun
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WorkingStatusLine
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.feature.chat.R

/** How the agent stands where the chat goes on: [phone]'s status there, or [machine]'s state. */
internal class AgentThere(val phone: AgentPhoneStatus, val machine: MachineAgentState?, val denied: Boolean = false) {
    fun ready(onMachine: Boolean): Boolean = when {
        !onMachine -> phone in AgentMoves.PHONE_READY
        denied -> true
        else -> machine?.checking == false && machine.status in READY_ENOUGH
    }

    private companion object {
        val READY_ENOUGH = setOf(
            MachineAgentState.Status.READY, MachineAgentState.Status.READY_NO_SIGN_IN, MachineAgentState.Status.INSTALLED, MachineAgentState.Status.UNKNOWN,
        )
    }
}

/** What the review says. [machine], [from]: the machine it goes to and comes from; null: the phone. */
internal class ContinueReview(
    val spec: ExternalAgentSpec,
    val machine: String?,
    val folder: String,
    val there: AgentThere,
    val from: String?,
    val working: Boolean,
    /** Messages waiting in the old chat's queue. */
    val queued: Int,
    val plan: ContinuePlan,
    val run: MoveRun?,
) {
    fun mayGo(note: String): Boolean = note.isNotBlank() && there.ready(machine != null)
}

internal class ContinueActions(
    val onContinue: (note: String, oldMayRun: Boolean, filesDiffer: Boolean) -> Unit = { _, _, _ -> },
    val onCancel: () -> Unit = {},
    val onDismiss: () -> Unit = {},
    val onReplan: () -> Unit = {},
    val onOpenLinux: () -> Unit = {},
    val there: MachineAgentActions = MachineAgentActions(),
)

/**
 * The review before a chat goes on elsewhere: how the agent stands there, what happens to the files and the conversation,
 * what stays behind, and the note to read and edit. Nothing has changed until Continue there; while it runs, its step.
 */
@Composable
internal fun ContinueOnSheet(
    review: ContinueReview,
    actions: ContinueActions,
    /** The note as the user changed it, null while they haven't; the caller keeps it while an install or a sign-in shows instead. */
    edited: String? = null,
    onEdit: (String) -> Unit = {},
) {
    val made = (review.plan as? ContinuePlan.Ready)?.plan?.note
    val note = edited ?: made.orEmpty()
    val step = review.run?.takeIf { it.running }?.step
    LocusSheet(
        title = review.machine?.let { stringResource(R.string.continue_on_machine, it) } ?: stringResource(R.string.continue_on_phone),
        subtitle = stringResource(R.string.external_header, review.spec.name, review.folder),
        onDismiss = actions.onDismiss,
        dismissible = step == null,
        unsavedChanges = step == null && edited != null && edited != made,
        action = stringResource(actionLabel(review.working, step)),
        actionTone = if (step != null) Tone.Critical else Tone.Brand,
        // The last step is one write: too late to cancel.
        actionEnabled = if (step != null) step != MoveRun.Step.SWITCHING else made != null && review.mayGo(note),
        onAction = { if (step != null) actions.onCancel() else actions.onContinue(note, false, false) },
    ) {
        if (step != null) {
            WorkingStatusLine(stepText(review, step), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, maxLines = STEP_LINES)
            Says(stringResource(R.string.continue_on_running_note))
        } else {
            review.run?.problem?.let { ProblemThere(review, it, note, actions) }
            if (review.working) Banner(stringResource(R.string.continue_on_working, review.spec.name), Tone.Caution)
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(Spacing.md)) { There(review, actions) }
            Plan(review, note, onEdit, actions.onReplan)
        }
    }
}

private fun actionLabel(working: Boolean, step: MoveRun.Step?): Int = when {
    step != null -> R.string.agents_cancel
    working -> R.string.continue_on_stop_and_go
    else -> R.string.continue_on_go
}

/** What happens, what stays and the note, or that they're being put together or couldn't be. */
@Composable
private fun Plan(review: ContinueReview, note: String, onEdit: (String) -> Unit, onReplan: () -> Unit) {
    when (val p = review.plan) {
        ContinuePlan.Loading -> WorkingStatusLine(stringResource(R.string.continue_on_preparing))
        is ContinuePlan.Failed -> Banner(p.message.ifBlank { stringResource(R.string.continue_on_failed) }, Tone.Critical, title = stringResource(R.string.continue_on_no_note), actionsBelow = true) {
            TextButton(onClick = onReplan) { Text(stringResource(R.string.agents_try_again)) }
        }
        is ContinuePlan.Ready -> {
            WhatHappens(review, p.plan)
            StaysBehind(review, p.plan)
            Note(review.spec.name, note, onEdit)
        }
    }
}

private const val STEP_LINES = 3

/** The agent there, with what it needs first. */
@Composable
private fun There(review: ContinueReview, actions: ContinueActions) {
    val spec = review.spec
    val machine = review.machine
    val state = review.there.machine
    when {
        machine == null -> OnPhone(review, actions)
        review.there.denied -> DeniedBody(spec, machine)
        state?.status == null || state.checking -> WorkingStatusLine(stringResource(R.string.agents_machine_checking, spec.name, machine), maxLines = 2)
        review.there.ready(onMachine = true) -> {
            val (label, tone) = machineLabel(state)
            WrappingStatusLine(stringResource(R.string.continue_on_agent_state, spec.name, label), tone)
            if (state.status == MachineAgentState.Status.UNKNOWN) Says(stringResource(R.string.agents_machine_unknown_body))
        }
        else -> MachineBody(spec, machine, state, actions.there)
    }
}

@Composable
private fun OnPhone(review: ContinueReview, actions: ContinueActions) {
    val spec = review.spec
    val (label, tone) = statusLabel(review.there.phone)
    WrappingStatusLine(stringResource(R.string.continue_on_agent_state, spec.name, label), tone)
    when (review.there.phone) {
        AgentPhoneStatus.LINUX_MISSING -> {
            Says(stringResource(R.string.agents_linux_missing_body))
            Button(onClick = actions.onOpenLinux) { Text(stringResource(R.string.agents_set_up_linux)) }
        }
        AgentPhoneStatus.NOT_INSTALLED -> if (spec.runsOnPhone && !spec.phoneWithdrawn && !spec.custom) Button(onClick = actions.there.onInstall) { Text(stringResource(R.string.agents_install)) }
        AgentPhoneStatus.NEEDS_SIGN_IN -> if (spec.login != null) Button(onClick = actions.there.onSignIn) { Text(stringResource(R.string.agents_sign_in)) } else spec.desktopSignIn?.let { CommandToCopy(it) }
        else -> Unit
    }
}

/** The files and the conversation, each in a sentence. */
@Composable
private fun WhatHappens(review: ContinueReview, plan: MovePlan) {
    val name = review.spec.name
    SectionLabel(stringResource(R.string.continue_on_files))
    Says(
        when (plan.files) {
            MoveFiles.SYNC_UP -> stringResource(R.string.continue_on_files_up, review.folder, review.machine.orEmpty())
            MoveFiles.SYNC_DOWN -> stringResource(R.string.continue_on_files_down, review.from.orEmpty())
            MoveFiles.NONE -> stringResource(R.string.continue_on_files_none, name, review.folder)
        },
    )
    if (plan.changed.isNotEmpty()) Says(stringResource(R.string.continue_on_changed, name, names(plan.changed)))
    SectionLabel(stringResource(R.string.continue_on_conversation))
    Says(stringResource(R.string.continue_on_conversation_note, name))
}

@Composable
private fun StaysBehind(review: ContinueReview, plan: MovePlan) {
    SectionLabel(stringResource(R.string.continue_on_stays))
    if (plan.files != MoveFiles.NONE) Says(stringResource(R.string.continue_on_stays_git))
    if (plan.secrets.isNotEmpty()) Says(stringResource(R.string.continue_on_stays_secrets, names(plan.secrets)))
    if (plan.stays.isNotEmpty()) Says(stringResource(R.string.continue_on_stays_other, names(plan.stays)))
    if (review.queued > 0) Says(pluralStringResource(R.plurals.continue_on_stays_queue, review.queued, review.queued))
    Says(stringResource(R.string.continue_on_stays_chat, review.spec.name))
}

@Composable
private fun Note(name: String, note: String, onEdit: (String) -> Unit) {
    SectionLabel(stringResource(R.string.continue_on_note))
    OutlinedTextField(note, onEdit, Modifier.fillMaxWidth(), textStyle = LocusType.rowSupporting, label = { Text(stringResource(R.string.continue_on_note_for, name)) }, isError = note.isBlank())
    SupportingText(stringResource(if (note.isBlank()) R.string.continue_on_note_empty else R.string.continue_on_note_hint, name))
}

@Composable
private fun stepText(review: ContinueReview, step: MoveRun.Step): String = when (step) {
    MoveRun.Step.CHECKING -> stringResource(R.string.continue_on_step_checking)
    MoveRun.Step.STOPPING -> review.from?.let { stringResource(R.string.continue_on_step_stopping_machine, review.spec.name, it.ifEmpty { stringResource(R.string.continue_on_old_computer) }) } ?: stringResource(R.string.continue_on_step_stopping_phone, review.spec.name)
    MoveRun.Step.FILES -> stringResource(R.string.continue_on_step_files)
    MoveRun.Step.SWITCHING -> stringResource(R.string.continue_on_step_switching)
}
