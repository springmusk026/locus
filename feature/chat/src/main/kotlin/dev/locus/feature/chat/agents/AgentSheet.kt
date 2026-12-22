package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.InstallStep
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.CriticalOutlinedButton
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.R
import dev.locus.feature.chat.SheetRow

/** One agent: where it runs, how to install it and sign in, and Start chat. */
@Composable
internal fun AgentSheet(
    row: AgentRow,
    canStart: Boolean,
    onDismiss: () -> Unit,
    onStart: () -> Unit,
    onInstall: () -> Unit,
    /** Opens the sign-in sheet. */
    onSignIn: () -> Unit,
    /** Locus's terminal with this command typed in. */
    onTerminal: (String) -> Unit,
    onSignOut: () -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
    onOpenLinux: () -> Unit,
    /** The agent's earlier sessions here; null when it doesn't run on the phone yet. */
    onSessions: (() -> Unit)? = null,
    /** Its plan quota section (docs/design/external-agents.md, "Plan quota"); null: none. */
    plan: QuotaView? = null,
    now: Long = System.currentTimeMillis(),
    onRefreshQuota: () -> Unit = {},
) {
    val spec = row.spec
    val (label, _) = statusLabel(row.status)
    LocusSheet(
        title = spec.name,
        subtitle = label,
        onDismiss = onDismiss,
        action = stringResource(R.string.agents_start_chat),
        actionEnabled = canStart,
        onAction = onStart,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
            AgentLogo(spec, size = IconSize.hero)
            SupportingText(if (spec.custom) stringResource(R.string.agents_custom_about) else stringResource(R.string.agents_about, spec.name), Modifier.weight(1f), style = LocusType.rowSupporting)
        }
        // A withdrawn agent can't be installed: its phone section says so, and where it does run.
        if (!canStart && !row.withdrawnHere) SupportingText(stringResource(R.string.agents_cant_start_yet), style = LocusType.rowSupporting)
        PhoneSection(row, onInstall, onOpenLinux)
        if (onSessions != null) {
            CardGroup {
                SheetRow(LocusIcons.Chats, stringResource(R.string.external_sessions_title), stringResource(R.string.external_previous_sessions_hint), onClick = onSessions) { RowChevron() }
            }
        }
        SignInSection(row, onSignIn, onTerminal, onSignOut)
        if (plan != null) PlanSection(spec.name, plan, now, onRefresh = onRefreshQuota, onTerminal = onTerminal)
        if (spec.custom) {
            ActionRow(contentPadding = PaddingValues()) {
                OutlinedButton(onClick = onEdit) { Text(stringResource(R.string.agents_edit)) }
                CriticalOutlinedButton(stringResource(R.string.agents_remove), onClick = onRemove)
            }
        } else {
            ComputerSection(spec)
        }
    }
}

/** On the phone: the custom command, or how the agent stands in Locus's Linux and its install steps. */
@Composable
private fun PhoneSection(row: AgentRow, onInstall: () -> Unit, onOpenLinux: () -> Unit) {
    val spec = row.spec
    SectionLabel(stringResource(R.string.agents_on_phone))
    when {
        spec.custom -> {
            SupportingText(stringResource(R.string.agents_custom_command))
            CommandBlock(spec.command)
        }
        !spec.runsOnPhone -> SupportingText(stringResource(R.string.agents_no_phone_build, spec.name), style = LocusType.rowSupporting)
        spec.phoneWithdrawn -> WithdrawnStatus(row)
        row.status == AgentPhoneStatus.LINUX_MISSING -> {
            SupportingText(stringResource(R.string.agents_linux_missing_body), style = LocusType.rowSupporting)
            OutlinedButton(onClick = onOpenLinux) { Text(stringResource(R.string.agents_set_up_linux)) }
        }
        row.status == AgentPhoneStatus.NOT_INSTALLED || row.status == AgentPhoneStatus.CHECKING -> {
            SupportingText(stringResource(R.string.agents_install_steps), style = LocusType.rowSupporting)
            spec.phoneInstall.orEmpty().forEachIndexed { i, step -> InstallStepRow(i + 1, step) }
            Button(onClick = onInstall, enabled = row.status == AgentPhoneStatus.NOT_INSTALLED) { Text(stringResource(R.string.agents_install)) }
        }
        else -> SupportingText(stringResource(R.string.agents_installed_body), style = LocusType.rowSupporting)
    }
    if (spec.prootRisk && spec.runsOnPhone) {
        Banner(stringResource(R.string.agents_proot_risk), Tone.Caution, title = stringResource(R.string.agents_proot_risk_title))
    }
}

/**
 * A withdrawn agent ([ExternalAgentSpec.phoneWithdrawn]) on the phone: never install steps. Not there (or no Linux): why it
 * can't be installed; still being checked: that; there: as for any installed agent.
 */
@Composable
private fun WithdrawnStatus(row: AgentRow) {
    val text = when (row.status) {
        AgentPhoneStatus.DESKTOP_ONLY, AgentPhoneStatus.NOT_INSTALLED, AgentPhoneStatus.LINUX_MISSING -> stringResource(R.string.agents_phone_withdrawn, row.spec.name)
        AgentPhoneStatus.CHECKING -> stringResource(R.string.agents_status_checking)
        else -> stringResource(R.string.agents_installed_body)
    }
    SupportingText(text, style = LocusType.rowSupporting)
}

/**
 * Signing in on the phone: Sign in opens the sheet that runs the agent's own sign-in hidden (the
 * terminal stays a small link); signed in, Sign out. An agent without a sheet sign-in (OpenCode asks
 * which provider in a picker) keeps the terminal.
 */
@Composable
private fun SignInSection(row: AgentRow, onSignIn: () -> Unit, onTerminal: (String) -> Unit, onSignOut: () -> Unit) {
    val spec = row.spec
    val mode = signInMode(row) ?: return
    val command = spec.signIn
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        when (mode) {
            SignInMode.IN_CHAT -> Unit
            SignInMode.OPTIONAL -> SectionLabel(stringResource(R.string.agents_sign_in_optional))
            else -> SectionLabel(stringResource(R.string.agents_sign_in))
        }
        when (mode) {
            SignInMode.IN_CHAT -> SupportingText(stringResource(R.string.agents_sign_in_in_chat, spec.name), style = LocusType.rowSupporting)
            SignInMode.SIGNED_IN -> {
                SupportingText(stringResource(R.string.agents_signed_in_body, spec.name), style = LocusType.rowSupporting)
                if (spec.signOut != null) OutlinedButton(onClick = onSignOut) { Text(stringResource(R.string.agents_sign_out)) }
            }
            SignInMode.OPTIONAL -> {
                SupportingText(stringResource(R.string.agents_sign_in_optional_body, spec.name), style = LocusType.rowSupporting)
                OutlinedButton(onClick = { if (spec.login != null) onSignIn() else onTerminal(command.orEmpty()) }) {
                    Icon(LocusIcons.Terminal, contentDescription = null, Modifier.padding(end = Spacing.sm))
                    Text(stringResource(R.string.agents_sign_in_provider))
                }
            }
            SignInMode.SHEET -> {
                SupportingText(stringResource(R.string.agents_sign_in_sheet_body, spec.name), style = LocusType.rowSupporting)
                Button(onClick = onSignIn) { Text(stringResource(R.string.agents_sign_in)) }
                if (command != null) {
                    TextButton(onClick = { onTerminal(command) }) {
                        Icon(LocusIcons.Terminal, contentDescription = null, Modifier.padding(end = Spacing.sm))
                        Text(stringResource(R.string.signin_terminal), style = LocusType.label)
                    }
                }
            }
            SignInMode.TERMINAL -> {
                SupportingText(stringResource(R.string.agents_sign_in_body, spec.name), style = LocusType.rowSupporting)
                CommandBlock(command.orEmpty())
                OutlinedButton(onClick = { onTerminal(command.orEmpty()) }) {
                    Icon(LocusIcons.Terminal, contentDescription = null, Modifier.padding(end = Spacing.sm))
                    Text(stringResource(R.string.agents_sign_in_terminal))
                }
            }
        }
    }
}

internal enum class SignInMode { IN_CHAT, SIGNED_IN, OPTIONAL, SHEET, TERMINAL }

/**
 * An agent that needs no sign-in, not known to be signed in and not asked for one by a chat: signing in is only
 * offered. A running one is here only when it isn't signed in ([AgentRow.signedIn] goes first).
 */
private val OPTIONAL_SIGN_IN = setOf(
    AgentPhoneStatus.READY_NO_SIGN_IN, AgentPhoneStatus.INSTALLED, AgentPhoneStatus.CHECKING_SIGN_IN, AgentPhoneStatus.RUNNING,
)

/** What the sheet says about signing in: nothing (null), "it asks in the chat", signed in, optional, the sheet, or the terminal. */
internal fun signInMode(row: AgentRow): SignInMode? {
    val spec = row.spec
    val onPhone = spec.runsOnPhone && phoneReady(row)
    val nothingToRun = spec.login == null && spec.signIn == null
    return when {
        !onPhone -> SignInMode.IN_CHAT.takeIf { spec.runsOnPhone && nothingToRun && !spec.custom }
        nothingToRun -> null
        // Signed in whatever it's doing: a chat running with it doesn't make signing in optional again (#733).
        row.signedIn && spec.credentialCheck != null -> SignInMode.SIGNED_IN
        // Works without a sign-in (its free models): signing in is offered, not asked for.
        spec.signInOptional && row.status in OPTIONAL_SIGN_IN -> SignInMode.OPTIONAL
        spec.login != null -> SignInMode.SHEET
        else -> SignInMode.TERMINAL
    }
}

/** On a computer: install and sign in there, then chat over the project's SSH link. */
@Composable
private fun ComputerSection(spec: ExternalAgentSpec) {
    SectionLabel(stringResource(R.string.agents_on_computer))
    SupportingText(stringResource(R.string.agents_computer_body), style = LocusType.rowSupporting)
    CommandBlock(spec.desktopInstall)
    spec.desktopSignIn?.let { cmd ->
        SupportingText(stringResource(R.string.agents_computer_sign_in))
        CommandBlock(cmd)
    }
    SupportingText(stringResource(R.string.agents_checked_against, spec.source))
}

@Composable
private fun InstallStepRow(n: Int, step: InstallStep) {
    val what = when (step.kind) {
        InstallStep.Kind.PACKAGES -> stringResource(R.string.agents_step_packages, step.command.substringAfter("apk add ").removePrefix("--no-progress ").trim())
        InstallStep.Kind.NPM -> stringResource(R.string.agents_step_npm, step.subject ?: step.command.substringAfter("npm install -g ").trim())
        InstallStep.Kind.DOWNLOAD -> stringResource(R.string.agents_step_download)
        InstallStep.Kind.SETTING -> stringResource(R.string.agents_step_setting, step.command.substringBefore(" ||").trim())
        InstallStep.Kind.NODE_LAUNCHER -> stringResource(R.string.agents_step_node_launcher)
    }
    Row(verticalAlignment = Alignment.Top) {
        Text(stringResource(R.string.agents_step_number, n), style = LocusType.rowSupporting, modifier = Modifier.padding(end = Spacing.sm))
        SupportingText(what, Modifier.weight(1f), style = LocusType.rowSupporting)
    }
}

/** Signing out of an agent, or removing a custom one: asked first. */
@Composable
internal fun ConfirmAgentSheet(signOut: Boolean, row: AgentRow, actions: AgentsActions, close: () -> Unit) {
    ConfirmSheet(
        title = if (signOut) stringResource(R.string.agents_sign_out_title, row.spec.name) else stringResource(R.string.agents_remove_title, row.spec.name),
        message = if (signOut) stringResource(R.string.agents_sign_out_body, row.spec.name) else stringResource(R.string.agents_remove_body),
        confirmLabel = stringResource(if (signOut) R.string.agents_sign_out else R.string.agents_remove),
        onConfirm = {
            close()
            if (signOut) actions.onSignOut(row.spec.id) else actions.onRemoveCustom(row.spec.id)
        },
        onDismiss = close,
        tone = Tone.Critical,
    )
}

/** The agent's earlier sessions in the screen's folder (session/list), from its sheet. */
@Composable
internal fun AgentSessionsSheet(row: AgentRow, sessions: SessionsUi?, actions: AgentsActions, close: () -> Unit) {
    // Asked for when the sheet opens, and again when it comes back after the app was away.
    LaunchedEffect(row.spec.id) { if (sessions == null) actions.onShowSessions(row.spec.id) }
    SessionsSheet(
        agentName = row.spec.name,
        state = sessions ?: SessionsUi.Loading,
        onOpen = { close(); actions.onOpenSession(it) },
        onMore = actions.onMoreSessions,
        onRetry = { actions.onShowSessions(row.spec.id) },
        onDismiss = { actions.onHideSessions(); close() },
    )
}
