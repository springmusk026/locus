package dev.locus.feature.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.rememberTypedSecret
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import dev.locus.core.designsystem.ProseField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.CriticalOutlinedButton
import dev.locus.core.designsystem.KeyValueRow
import dev.locus.core.designsystem.SettingsLink
import dev.locus.core.model.AgentAwayLimit
import dev.locus.core.model.SettingsDestination
import dev.locus.core.designsystem.Segmented
import dev.locus.core.designsystem.helperTimeLimitLabel
import androidx.compose.ui.platform.LocalResources
import androidx.compose.foundation.layout.padding
import dev.locus.core.designsystem.LocalNetworkNote
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.rememberLocalNetworkGate
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusPill
import dev.locus.core.model.SshHost
import dev.locus.core.ui.SshAuthFields
import dev.locus.core.ui.SshAddressFields
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import androidx.compose.runtime.saveable.listSaver
import dev.locus.core.ui.sshEditorSave
import dev.locus.core.ui.sshHostSubtitle
import dev.locus.core.ui.sshNeedsSecret
import dev.locus.core.ui.sshSecretReady
import java.util.UUID
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.RowChevron

private const val MINUTES_PER_HOUR = 60

/** Machines Locus can reach over SSH, each pinned to its host key. */
@Composable
internal fun SshSettings(
    state: SettingsUiState,
    onBack: () -> Unit,
    onProbe: (String, Int, (Result<String>) -> Unit) -> Unit,
    onSaveSsh: (SshHost, String?, String?, String?, SaveResult) -> Unit,
    onDeleteSsh: (String) -> Unit,
    onSetAgentAway: (Int) -> Unit = {},
) {
    // Saved, so the editor stays open (with its fields) when the phone turns.
    var editingSsh by rememberSaveable(stateSaver = SshHostSaver) { mutableStateOf<SshHost?>(null) }

    SettingsPageScaffold(stringResource(R.string.settings_ssh_title), onBack) {
        item { SectionLabel(stringResource(R.string.settings_ssh_section), Modifier.setting(Setting.Machines), large = true) }
        item {
            JoinedList {
                state.sshHosts.forEach { host ->
                    piece {
                        ListRow(
                            title = host.alias,
                            modifier = Modifier.settingAnchor(Setting.machine(host.id)),
                            subtitle = sshHostSubtitle(host),
                            titleMaxLines = 2,
                            subtitleMaxLines = 2,
                            onClick = { editingSsh = host },
                            leading = { IconTile(LocusIcons.Server) },
                            trailing = { RowChevron() },
                            // Under the address: beside it, both would be cut short.
                            meta = if (host.fingerprint.isBlank()) { { StatusPill(stringResource(R.string.settings_ssh_pill_check_key), Tone.Caution) } } else null,
                        )
                    }
                }
                piece { Box(Modifier.setting(Setting.AddMachine)) { AddRow(stringResource(R.string.settings_ssh_add)) { editingSsh = SshHost(UUID.randomUUID().toString(), "", "", 22, "") } } }
            }
        }
        item { SectionNote(stringResource(R.string.settings_ssh_note), NotePadding) }
        item { SectionLabel(stringResource(R.string.settings_ssh_drop_section), Modifier.setting(Setting.ConnectionDrops), large = true) }
        item {
            val choices = AgentAwayLimit.CHOICES
            StateSurface(Tone.Neutral) {
                Segmented(
                    options = choices.map { h -> if (h == 0) stringResource(R.string.settings_ssh_drop_off) else helperTimeLimitLabel(LocalResources.current, h * MINUTES_PER_HOUR) },
                    selected = choices.indexOf(AgentAwayLimit.normalized(state.agentAwayHours)).coerceAtLeast(0),
                    onSelect = { onSetAgentAway(choices[it]) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        item { SectionNote(stringResource(R.string.settings_ssh_drop_note), NotePadding) }
        // The link's text lines up with the note above (its button has an xs inset of its own).
        item { SettingsLink(SettingsDestination.Permissions, Modifier.padding(start = Spacing.md)) }
    }

    SheetFor(editingSsh?.let { it to state }) { (host, state) ->
        SshHostEditor(
            initial = host,
            isNew = state.sshHosts.none { it.id == host.id },
            others = state.sshHosts,
            onProbe = onProbe,
            onSave = { h, pw, key, pass, done -> onSaveSsh(h, pw, key, pass) { problem -> if (problem == null) editingSsh = null else done(problem) } },
            onDelete = { onDeleteSsh(host.id); editingSsh = null },
            onDismiss = { editingSsh = null },
        )
    }
}

@Composable
private fun SshHostEditor(
    initial: SshHost,
    isNew: Boolean,
    /** The saved machines: an alias one of them has already (in any case) can't be saved. */
    others: List<SshHost>,
    onProbe: (String, Int, (Result<String>) -> Unit) -> Unit,
    onSave: (SshHost, String?, String?, String?, SaveResult) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    var alias by rememberSaveable { mutableStateOf(initial.alias) }
    var host by rememberSaveable { mutableStateOf(initial.host) }
    var port by rememberSaveable { mutableStateOf(initial.port.toString()) }
    var user by rememberSaveable { mutableStateOf(initial.user) }
    var method by rememberSaveable { mutableStateOf(initial.authMethod) }
    // One field per method, so a password typed before switching to a key doesn't carry over.
    var privateKey by rememberTypedSecret("ssh-key:${initial.id}")
    var password by rememberTypedSecret("ssh-password:${initial.id}")
    var passphrase by rememberTypedSecret("ssh-passphrase:${initial.id}")
    var fingerprint by rememberSaveable { mutableStateOf(initial.fingerprint) }
    var checking by remember { mutableStateOf(false) }
    var probeError by remember { mutableStateOf<String?>(null) }
    var confirmRemove by rememberSaveable { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<UiText?>(null) }
    // Each check gets a number: an edit of the address starts a new one, so an answer for the old address is dropped.
    var probe by remember { mutableIntStateOf(0) }
    val addressEdited = { fingerprint = ""; probe++; checking = false; probeError = null }
    val aliasTaken = SshHost.aliasTaken(others, alias, initial.id)
    val localNetwork = rememberLocalNetworkGate()
    val unsaved = alias != initial.alias || host != initial.host || port != initial.port.toString() || user != initial.user || method != initial.authMethod ||
        listOf(privateKey, password, passphrase).any { it.isNotEmpty() }

    LocusSheet(
        title = if (isNew) stringResource(R.string.settings_ssh_editor_title) else initial.alias,
        subtitle = stringResource(R.string.settings_ssh_editor_subtitle),
        onDismiss = onDismiss,
        action = stringResource(R.string.settings_ssh_trust_and_save),
        actionEnabled = alias.isNotBlank() && !aliasTaken && host.isNotBlank() && user.isNotBlank() && fingerprint.isNotBlank() &&
            sshSecretReady(method, initial.authMethod, isNew, privateKey, password),
        unsavedChanges = unsaved,
        problem = saveError?.asString(),
        onAction = {
            val saved = initial.copy(alias = alias.trim(), host = host, port = port.toIntOrNull() ?: 22, user = user, auth = method.id, fingerprint = fingerprint)
            val save = sshEditorSave(saved, privateKey, password, passphrase)
            saveError = null
            localNetwork.run(host) { onSave(save.host, save.password, save.privateKey, save.passphrase) { saveError = it } }
        },
    ) {
        ProseField(
            alias, { alias = it },
            label = stringResource(R.string.settings_ssh_name),
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            isError = aliasTaken,
            supportingText = if (aliasTaken) stringResource(R.string.settings_ssh_name_taken) else null,
        )
        SshAddressFields(
            host, { host = it; addressEdited() },
            port, { port = it; addressEdited() },
            hostLabel = stringResource(R.string.settings_ssh_host),
            portLabel = stringResource(R.string.settings_ssh_port),
        )
        LocalNetworkNote(host, localNetwork)
        OutlinedTextField(
            user, { user = it.trim() },
            label = { Text(stringResource(R.string.settings_ssh_user)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
        SshAuthFields(
            method, { method = it },
            privateKey, { privateKey = it },
            password, { password = it },
            passphrase, { passphrase = it },
            needsSecret = sshNeedsSecret(method, initial.authMethod, isNew),
        )
        // A saved machine without a trusted key: a restore or a change outside Locus took it away.
        if (!isNew && initial.fingerprint.isBlank() && fingerprint.isBlank()) {
            Text(stringResource(R.string.settings_ssh_key_unconfirmed), style = LocusType.supporting, color = Locus.colors.onCautionContainer)
        }
        // The key that Trust and save would trust, always shown; editing the address clears it.
        if (fingerprint.isNotBlank()) {
            JoinedList { piece { KeyValueRow(stringResource(R.string.settings_ssh_host_key), fingerprint, mono = true)  }
            }
            SupportingText(stringResource(R.string.settings_ssh_host_key_hint))
        } else {
            TextButton(enabled = host.isNotBlank() && !checking, onClick = {
                // The probe is the first connection to the machine, so ask before it.
                localNetwork.run(host) {
                    checking = true
                    probeError = null
                    val mine = ++probe
                    onProbe(host, port.toIntOrNull() ?: 22) { result ->
                        if (mine != probe) return@onProbe
                        checking = false
                        result.onSuccess { fingerprint = it }.onFailure { probeError = it.message }
                    }
                }
            }) { Text(stringResource(if (checking) R.string.settings_ssh_checking else R.string.settings_ssh_check)) }
            probeError?.let { Text(it, color = Locus.colors.critical, style = LocusType.supporting) }
        }
        if (!isNew) CriticalOutlinedButton(stringResource(R.string.settings_ssh_remove), onClick = { confirmRemove = true })
    }
    // Removing deletes the saved key or password and the trusted host key with it, which can't be undone.
    SheetWhen(confirmRemove) {
        ConfirmSheet(
            title = stringResource(R.string.settings_ssh_remove_title, initial.alias),
            message = stringResource(R.string.settings_ssh_remove_message),
            confirmLabel = stringResource(R.string.settings_ssh_remove),
            tone = Tone.Critical,
            onConfirm = { confirmRemove = false; onDelete() },
            onDismiss = { confirmRemove = false },
        )
    }
}

/** Keeps the host being edited across a rotation; its secrets stay in memory only ([rememberTypedSecret]). */
internal val SshHostSaver = listSaver<SshHost?, Any>(
    save = { host -> if (host == null) emptyList() else listOf(host.id, host.alias, host.host, host.port, host.user, host.auth, host.fingerprint) },
    restore = { v -> if (v.isEmpty()) null else SshHost(v[0] as String, v[1] as String, v[2] as String, v[3] as Int, v[4] as String, v[5] as String, v[6] as String) },
)
