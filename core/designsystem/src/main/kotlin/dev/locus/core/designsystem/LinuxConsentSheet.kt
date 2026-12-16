package dev.locus.core.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

/**
 * The Linux install notice (docs/design/linux-setup.md, "Consent"), shown once before Linux is first
 * downloaded: what comes from where, that nobody reviews it, that it runs with Locus's permissions
 * (SECURITY.md, "Linux commands and the app's uid"), and [estimate] ("About 20 MB to download…"). Nothing is
 * downloaded until "I understand, install".
 */
@Composable
fun LinuxConsentSheet(
    estimate: String,
    onAccept: () -> Unit,
    onDismiss: () -> Unit,
    /** What's downloaded; Linux's own list by default, a coding agent's install says its own. */
    download: String = stringResource(R.string.designsystem_linux_consent_download_body),
    title: String = stringResource(R.string.designsystem_linux_consent_title),
) {
    ConfirmSheet(
        title = title,
        message = stringResource(R.string.designsystem_linux_consent_message),
        confirmLabel = stringResource(R.string.designsystem_linux_consent_accept),
        dismissLabel = stringResource(R.string.designsystem_linux_consent_not_now),
        onConfirm = onAccept,
        onDismiss = onDismiss,
    ) {
        CardGroup {
            ConsentRow(LocusIcons.Import, R.string.designsystem_linux_consent_download_title, download)
            GroupDivider()
            ConsentRow(LocusIcons.Alert, R.string.designsystem_linux_consent_review_title, stringResource(R.string.designsystem_linux_consent_review_body))
            GroupDivider()
            ConsentRow(LocusIcons.Shield, R.string.designsystem_linux_consent_rights_title, stringResource(R.string.designsystem_linux_consent_rights_body))
            GroupDivider()
            ConsentRow(LocusIcons.Gauge, R.string.designsystem_linux_consent_size_title, estimate)
        }
    }
}

@Composable
private fun ConsentRow(icon: androidx.compose.ui.graphics.vector.ImageVector, title: Int, body: String) {
    ListRow(
        title = stringResource(title),
        subtitle = body,
        titleMaxLines = 3,
        subtitleMaxLines = Int.MAX_VALUE,
        leading = { IconTile(icon) },
    )
}

/** The same notice before a coding agent's install in Locus's Linux, which downloads its npm package and what it needs. */
@Composable
fun AgentInstallConsentSheet(agentName: String, onAccept: () -> Unit, onDismiss: () -> Unit) {
    LinuxConsentSheet(
        estimate = stringResource(R.string.designsystem_linux_consent_agent_size),
        onAccept = onAccept,
        onDismiss = onDismiss,
        download = stringResource(R.string.designsystem_linux_consent_agent_download, agentName),
        title = stringResource(R.string.designsystem_linux_consent_agent_title, agentName),
    )
}
