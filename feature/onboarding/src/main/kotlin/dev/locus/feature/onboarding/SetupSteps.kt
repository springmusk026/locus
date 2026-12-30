package dev.locus.feature.onboarding

import androidx.compose.runtime.rememberUpdatedState
import dev.locus.core.data.integrations.ReachMeChannel
import dev.locus.core.ui.ReachMeSheet
import dev.locus.core.ui.EmailSheet
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.LocalNetworkGate
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.ui.McpSignInSheet
import dev.locus.core.designsystem.rememberTypedSecret
import androidx.compose.ui.platform.LocalResources
import dev.locus.core.designsystem.PasswordField
import dev.locus.core.ui.SshAddressFields
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.UiText
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import dev.locus.core.designsystem.ProseField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import dev.locus.core.agent.integrations.Integration
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.ui.SshAuthFields
import dev.locus.core.ui.TelegramSheet
import dev.locus.core.ui.asString
import dev.locus.core.ui.descriptionText
import dev.locus.core.ui.displayName
import dev.locus.core.ui.keyHelpText
import dev.locus.core.ui.keyLabelText
import dev.locus.core.ui.linkLabelText
import dev.locus.core.ui.sshHostSubtitle
import dev.locus.core.designsystem.IntegrationIcon
import dev.locus.core.designsystem.LocalNetworkNote
import dev.locus.core.ui.CleartextNote
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.StatusPill
import dev.locus.core.designsystem.Tone
import dev.locus.core.ui.summaryText

// ---- SSH -----------------------------------------------------------------------------------------

@Composable
internal fun SshStep(state: OnboardingUiState, viewModel: OnboardingViewModel, localNetwork: LocalNetworkGate) {
    var adding by rememberSaveable { mutableStateOf(false) }
    StepHeading(stringResource(R.string.onboarding_ssh_title), stringResource(R.string.onboarding_ssh_body))
    if (state.sshHosts.isNotEmpty()) {
        JoinedList {
            state.sshHosts.forEach { h -> piece { ListRow(h.alias, subtitle = sshHostSubtitle(h), subtitleMaxLines = 2, leading = { ShapedIcon(LocusIcons.Server) }, strong = true) } }
        }
    }
    AddRow(stringResource(R.string.onboarding_ssh_add_label), LocusIcons.Server) { viewModel.editSsh { it }; adding = true }
    JobStatus(viewModel.sshSave.copy(running = false, error = null), "")
    // The form closes once the machine is saved; closed by hand, it keeps what was typed.
    LaunchedEffect(viewModel.sshSave.result) { if (viewModel.sshSave.result != null) adding = false }
    SheetWhen(adding) { MachineSheet(viewModel, localNetwork, onDismiss = { adding = false }) }
}

/** A machine's address and login, then its host key to compare before Locus trusts it. */
@Composable
private fun MachineSheet(viewModel: OnboardingViewModel, localNetwork: LocalNetworkGate, onDismiss: () -> Unit) {
    val d = viewModel.sshDraft
    val probing = viewModel.sshProbe.running
    val known = d.fingerprint != null
    LocusSheet(
        title = stringResource(R.string.onboarding_ssh_add_label),
        onDismiss = onDismiss,
        action = stringResource(if (known) R.string.onboarding_ssh_trust_add else R.string.onboarding_ssh_check_host_key),
        actionEnabled = if (known) d.canSave && !viewModel.sshSave.running else d.host.isNotBlank() && !probing,
        onAction = { if (known) viewModel.saveSsh() else localNetwork.run(d.host, viewModel::probeSsh) },
    ) {
        ProseField(d.alias, { v -> viewModel.editSsh { it.copy(alias = v) } }, label = stringResource(R.string.onboarding_ssh_name), singleLine = true)
        SshAddressFields(
            d.host, { v -> viewModel.editSsh { it.copy(host = v) } },
            d.port, { v -> viewModel.editSsh { it.copy(port = v) } },
            hostLabel = stringResource(R.string.onboarding_ssh_host),
            portLabel = stringResource(R.string.onboarding_ssh_port),
        )
        LocalNetworkNote(d.host, localNetwork)
        OutlinedTextField(d.user, { v -> viewModel.editSsh { it.copy(user = v.trim()) } }, label = { Text(stringResource(R.string.onboarding_ssh_user)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        SshAuthFields(
            d.method, { v -> viewModel.editSsh { it.copy(method = v) } },
            d.privateKey, { v -> viewModel.editSsh { it.copy(privateKey = v) } },
            d.password, { v -> viewModel.editSsh { it.copy(password = v) } },
            d.passphrase, { v -> viewModel.editSsh { it.copy(passphrase = v) } },
            needsSecret = true,
            secretNote = stringResource(R.string.onboarding_ssh_secret_note),
        )
        if (d.fingerprint != null) {
            Text(stringResource(R.string.onboarding_ssh_fingerprint_label), style = LocusType.label)
            OutputBlock(d.fingerprint)
            SupportingText(stringResource(R.string.onboarding_ssh_fingerprint_note))
        }
        JobStatus(viewModel.sshProbe.copy(result = null), stringResource(R.string.onboarding_ssh_connecting))
        JobStatus(viewModel.sshSave, stringResource(R.string.onboarding_shared_saving))
    }
}

// ---- Connectors ----------------------------------------------------------------------------------

@Composable
internal fun ConnectorsStep(state: OnboardingUiState, viewModel: OnboardingViewModel, localNetwork: LocalNetworkGate) {
    var keyFor by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    val res = LocalResources.current
    StepHeading(stringResource(R.string.onboarding_connectors_title), stringResource(R.string.onboarding_connectors_body))
    JoinedList {
        state.integrations.forEach { (integration, hasKey) ->
            piece {
                ListRow(
                    integration.displayName(res),
                    subtitle = integration.summaryText(res),
                    onClick = { keyFor = integration.id },
                    leading = { IntegrationIcon(integration.id) },
                    subtitleMaxLines = Int.MAX_VALUE,
                    // A saved key hasn't been tried, so it's set up, not connected; without one the row is an action.
                    trailing = {
                        if (hasKey) StatusPill(stringResource(R.string.onboarding_connectors_connected), Tone.Live)
                        else Text(stringResource(R.string.onboarding_connectors_add_key), style = LocusType.label, color = MaterialTheme.colorScheme.primary)
                    },
                    strong = true,
                )
            }
        }
    }
    AddRow(stringResource(R.string.onboarding_connectors_mcp_label), LocusIcons.Plug) { viewModel.startMcp(); adding = true }
    JobStatus(viewModel.mcpAdd.copy(running = false, error = null), "")
    SheetFor(state.integrations.firstOrNull { it.first.id == keyFor }) { (integration, hasKey) -> IntegrationSheet(integration, hasKey, viewModel, localNetwork) { keyFor = null } }
    // Closed by hand, the form keeps what was typed and the server goes on connecting.
    McpServerSheet(adding, viewModel, localNetwork, onDismiss = { adding = false })
    McpSignInSheet(viewModel.mcpConsent, onCancel = viewModel::cancelMcp)
}

/** The sheet [integration] needs: most take one key; the ones with a form or a test get the same sheet as in Settings. */
@Composable
private fun IntegrationSheet(integration: Integration, hasKey: Boolean, viewModel: OnboardingViewModel, localNetwork: LocalNetworkGate, onDismiss: () -> Unit) {
    when {
        // Telegram needs its chat found after you message the bot.
        integration.id == Integrations.telegram.id -> TelegramSheet(integration, hasKey, viewModel.telegram, onDismiss = onDismiss)
        // The mailbox is a form with a connection test.
        integration.id == Integrations.email.id -> EmailSheet(integration, hasKey, viewModel.email, onDismiss = onDismiss)
        // An address and a secret with a test.
        ReachMeChannel.of(integration.id) != null -> ReachMeSheet(integration, hasKey, viewModel.reachMe, onDismiss = onDismiss, localNetwork = localNetwork)
        else -> IntegrationKeySheet(integration, hasKey, onSave = { key, failed -> viewModel.setIntegrationKey(integration, key) { problem -> if (problem == null) onDismiss() else failed(problem) } }, onDismiss = onDismiss)
    }
}

@Composable
private fun McpServerSheet(open: Boolean, viewModel: OnboardingViewModel, localNetwork: LocalNetworkGate, onDismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("") }
    var token by rememberTypedSecret("setup-custom-mcp-token")
    val adding = viewModel.mcpAdd.running
    // Added: the form empties, ready for another, and closes.
    val close by rememberUpdatedState(onDismiss)
    LaunchedEffect(viewModel.mcpAdd.result) {
        if (viewModel.mcpAdd.result != null) { name = ""; url = ""; token = ""; close() }
    }
    SheetWhen(open) {
        LocusSheet(
            title = stringResource(R.string.onboarding_connectors_mcp_label),
            onDismiss = onDismiss,
            action = stringResource(if (adding) R.string.onboarding_connectors_mcp_connecting else R.string.onboarding_connectors_mcp_add),
            actionEnabled = name.isNotBlank() && hasWebScheme(url) && !adding,
            onAction = { localNetwork.run(url) { viewModel.addMcp(name, url, token) } },
        ) {
            ProseField(name, { name = it }, label = stringResource(R.string.onboarding_connectors_mcp_name), singleLine = true)
            OutlinedTextField(
                url, { url = it.trim() }, label = { Text(stringResource(R.string.onboarding_connectors_mcp_url)) }, placeholder = { Text(stringResource(R.string.onboarding_connectors_mcp_url_placeholder)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth(),
            )
            CleartextNote(url)
            LocalNetworkNote(url, localNetwork)
            PasswordField(token, { token = it.trim() }, label = stringResource(R.string.onboarding_connectors_mcp_token), supportingText = stringResource(R.string.onboarding_connectors_mcp_token_note))
            JobStatus(viewModel.mcpAdd, stringResource(R.string.onboarding_connectors_mcp_sign_in))
            if (adding) TextButton(onClick = viewModel::cancelMcp) { Text(stringResource(R.string.onboarding_shared_cancel)) }
        }
    }
}

private fun hasWebScheme(url: String): Boolean = url.startsWith("https://") || url.startsWith("http://")

@Composable
private fun IntegrationKeySheet(integration: Integration, hasKey: Boolean, onSave: (key: String?, onFailed: (UiText) -> Unit) -> Unit, onDismiss: () -> Unit) {
    var key by rememberTypedSecret("integration-key:${integration.id}")
    // Removing a saved key can't be undone (it isn't kept anywhere), so it asks first, as Settings does.
    var confirmRemove by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<UiText?>(null) }
    val problem = keyProblem(integration, key)
    val uri = LocalUriHandler.current
    val res = LocalResources.current
    LocusSheet(
        title = integration.displayName(res),
        subtitle = integration.descriptionText(res),
        onDismiss = onDismiss,
        action = stringResource(R.string.onboarding_connectors_key_save),
        actionEnabled = key.isNotBlank() && problem == null,
        onAction = { error = null; onSave(key) { error = it } },
    ) {
        PasswordField(
            key,
            { key = it },
            label = integration.keyLabelText(res).let { if (hasKey) stringResource(R.string.onboarding_connectors_key_label_saved, it) else it },
            isError = problem != null,
            supportingText = problem?.asString() ?: integration.keyHelpText(res),
        )
        // At a large font Remove key wraps under the link instead of squeezing beside it.
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { uri.openUri(integration.signupUrl) }) { Text(integration.linkLabelText(res)) }
            if (hasKey) TextButton(onClick = { confirmRemove = true }) { Text(stringResource(R.string.onboarding_connectors_key_remove), color = Locus.colors.onCriticalContainer) }
        }
        error?.let { WrappingStatusLine(it.asString(), Tone.Critical, maxLines = Int.MAX_VALUE) }
    }
    SheetWhen(confirmRemove) {
        val name = integration.displayName(res)
        ConfirmSheet(
            title = stringResource(R.string.onboarding_connectors_key_remove_title, name),
            message = stringResource(R.string.onboarding_connectors_key_remove_message, name),
            confirmLabel = stringResource(R.string.onboarding_connectors_key_remove),
            tone = Tone.Critical,
            onConfirm = { confirmRemove = false; error = null; onSave(null) { error = it } },
            onDismiss = { confirmRemove = false },
        )
    }
}
