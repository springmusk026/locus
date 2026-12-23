package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.rememberCopyFeedback
import dev.locus.feature.chat.R
import kotlinx.coroutines.launch

/**
 * An agent on the user's computer signs in there: the command to run on it, Copy, and Try again.
 * Locus can't run a sign-in on the machine for the user.
 */
@Composable
internal fun MachineSignInSheet(spec: ExternalAgentSpec, machine: String, onTryAgain: () -> Unit, onDismiss: () -> Unit) {
    val command = spec.desktopSignIn
    LocusSheet(
        title = stringResource(R.string.signin_machine_title, spec.name, machine),
        onDismiss = onDismiss,
        action = stringResource(R.string.signin_retry),
        onAction = onTryAgain,
    ) {
        SupportingText(
            if (command != null) stringResource(R.string.signin_machine_body, spec.name, machine) else stringResource(R.string.signin_machine_body_own, spec.name, machine),
            style = LocusType.rowSupporting,
        )
        if (command != null) {
            CommandToCopy(command)
        }
    }
}

/** A command the user runs on the machine themselves: all of it, and Copy. */
@Composable
internal fun CommandToCopy(command: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val copied = rememberCopyFeedback()
    val clipLabel = stringResource(R.string.signin_clip_command)
    CommandBlock(command, wrap = true)
    OutlinedButton(
        onClick = {
            scope.launch {
                clipboard.setClipEntry(ClipEntry(android.content.ClipData.newPlainText(clipLabel, command)))
                copied.copied()
            }
        },
        modifier = Modifier.heightIn(min = Sizes.touchTarget),
    ) {
        Icon(if (copied.shown) LocusIcons.Check else LocusIcons.Copy, contentDescription = null, Modifier.padding(end = Spacing.sm))
        Text(stringResource(if (copied.shown) R.string.signin_code_copied else R.string.signin_copy_command))
    }
}
