package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.feature.chat.R
import kotlinx.coroutines.launch

/** The sheets over the chat: an install, the sign-in (in place), and the agent's output. */
@Composable
internal fun ChatSheets(
    header: ExternalChatHeader,
    state: ExternalChatState,
    install: AgentInstall?,
    signIn: AgentSignIn?,
    actions: ExternalChatActions,
    signInOpen: Boolean,
    outputOpen: Boolean,
    onCloseSignIn: () -> Unit,
    onCloseOutput: () -> Unit,
) {
    SheetFor(install) { ChatInstallSheet(header, it, actions) }
    // With the sign-in it shows: that is cleared as soon as it worked, while the sheet still slides away saying so.
    SheetFor((header to signIn).takeIf { signInOpen && hasSignInSheet(header) }) { (header, signIn) -> ChatSignInSheet(header, signIn, actions, onCloseSignIn) }
    SheetFor(agentOutput(state).takeIf { outputOpen && it.isNotBlank() }) { AgentOutputSheet(header.spec.name, it, onCloseOutput) }
}

/** A sign-in the chat can show as a sheet: the agent's own login where it runs, or the computer's instructions. */
private fun hasSignInSheet(header: ExternalChatHeader) = header.where is ExternalWhere.Ssh || header.spec.login != null

/** In place in the chat: the agent's sign-in where it runs; without a login Locus can show there, or allowed to run, the command for the computer. */
@Composable
private fun ChatSignInSheet(header: ExternalChatHeader, signIn: AgentSignIn?, actions: ExternalChatActions, close: () -> Unit) {
    val machine = header.machine
    if (machine != null && !header.signsInOnMachine) {
        MachineSignInSheet(header.spec, machine, onTryAgain = { close(); actions.onReconnect() }, onDismiss = close)
    } else {
        SignInSheet(
            header.spec,
            signIn,
            SignInActions(
                onStart = actions.signIn.onStart,
                onSubmit = actions.signIn.onSubmit,
                onAnswer = actions.signIn.onAnswer,
                onCancel = actions.signIn.onCancel,
                onDismiss = { actions.signIn.onDismiss(); close() },
                onSignedIn = { close(); actions.signIn.onSignedIn() },
                onTerminal = { command -> close(); actions.signIn.onTerminal(command) },
            ),
            machine = machine,
        )
    }
}

/** The end of what the agent wrote to its error output, from the problem or sign-in it ended in. */
internal fun agentOutput(state: ExternalChatState): String = when (val phase = state.phase) {
    is ExternalPhase.SignIn -> phase.stderr
    is ExternalPhase.Offline -> when (val p = phase.problem) {
        is ExternalProblem.Timeout -> p.stderr
        is ExternalProblem.Exited -> p.stderr
        is ExternalProblem.Failed -> p.stderr
        is ExternalProblem.BadSystemCall -> p.stderr
        else -> ""
    }
    else -> ""
}

/** The agent's output when it stopped: what it said before it hung or ended, to read or copy into a report. */
@Composable
private fun AgentOutputSheet(name: String, output: String, onDismiss: () -> Unit) {
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    val clipLabel = stringResource(R.string.external_output_clip)
    LocusSheet(
        title = stringResource(R.string.external_output_title, name),
        onDismiss = onDismiss,
        action = stringResource(if (copied) R.string.signin_code_copied else R.string.external_output_copy),
        onAction = {
            scope.launch {
                clipboard.setClipEntry(androidx.compose.ui.platform.ClipEntry(android.content.ClipData.newPlainText(clipLabel, output)))
                copied = true
            }
        },
    ) {
        SupportingText(stringResource(R.string.external_output_body, name), style = LocusType.rowSupporting)
        SelectionContainer {
            CodeSurface(Modifier.fillMaxWidth()) {
                Text(output.trim(), Modifier.padding(Spacing.sm), style = LocusType.code)
            }
        }
    }
}

/** Installing the agent from the chat (it wasn't found); once done, the chat connects again. */
@Composable
private fun ChatInstallSheet(header: ExternalChatHeader, install: AgentInstall, actions: ExternalChatActions) {
    val dismiss = {
        actions.onDismissInstall()
        if (install.result == AgentInstall.Result.DONE) actions.onReconnect()
    }
    val machine = header.machine
    if (machine != null) {
        // As on the phone: once it's there the agent starts again, and asks for its sign-in if it needs one.
        MachineInstallSheet(header.spec, machine, install, onCancel = actions.onCancelInstall, onDismiss = dismiss, onRetry = actions.onInstall)
        return
    }
    InstallSheet(
        header.spec,
        install,
        AgentsActions(
            onInstall = { actions.onInstall() },
            onCancelInstall = actions.onCancelInstall,
            onDismissInstall = dismiss,
            onSignIn = actions.onOpenTerminal,
            onOpenLinux = actions.onOpenLinux,
        ),
        // Done starts the agent again; its sign-in check then opens the sign-in sheet. No other next step here.
        onSignInAgent = null,
    )
}
