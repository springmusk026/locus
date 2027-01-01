package dev.locus.core.ui

import dev.locus.core.model.asciiDigits
import android.content.res.Resources
import dev.locus.core.designsystem.ChoiceRow
import dev.locus.core.designsystem.PasswordField
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.platform.LocalDensity
import dev.locus.core.designsystem.Spacing
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import dev.locus.core.designsystem.SecretContent
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.R as DesignR
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.model.SshAuth
import dev.locus.core.model.SshHost

/** The login methods an SSH machine can use, in the order the editors show them. */
val SSH_AUTH_OPTIONS: List<Pair<SshAuth, Int>> = listOf(
    SshAuth.KEY to R.string.ui_ssh_auth_key,
    SshAuth.PASSWORD to R.string.ui_ssh_auth_password,
    SshAuth.NONE to DesignR.string.common_none,
)

/**
 * How an SSH machine logs in: private key, password or none. The key and the password are separate
 * fields, so text typed for one never shows up in (or gets saved as) the other.
 *
 * [needsSecret] is [sshNeedsSecret] for this editor: when false, a key or password is already saved and
 * a blank field keeps it. [secretNote] is shown under the key and password fields. The secret is the form's last field: Done.
 */
@Composable
fun SshAuthFields(
    method: SshAuth,
    onMethod: (SshAuth) -> Unit,
    privateKey: String,
    onPrivateKey: (String) -> Unit,
    password: String,
    onPassword: (String) -> Unit,
    passphrase: String,
    onPassphrase: (String) -> Unit,
    needsSecret: Boolean,
    secretNote: String? = null,
) {
    ChoiceRow(
        stringResource(R.string.ui_auth_method),
        SSH_AUTH_OPTIONS.map { stringResource(it.second) },
        selected = SSH_AUTH_OPTIONS.indexOfFirst { it.first == method },
        onSelect = { onMethod(SSH_AUTH_OPTIONS[it].first) },
    )
    val note: (@Composable () -> Unit)? = secretNote?.let { { Text(it) } }
    when (method) {
        SshAuth.NONE -> {
            Text(stringResource(R.string.ui_ssh_auth_none_title), style = LocusType.rowSupporting)
            SupportingText(stringResource(R.string.ui_ssh_auth_none_warning))
        }
        SshAuth.KEY -> {
            // The private key, as pasted, is as secret as the passphrase.
            SecretContent()
            OutlinedTextField(
                privateKey, onPrivateKey,
                label = { Text(stringResource(if (needsSecret) R.string.ui_ssh_key_paste else R.string.ui_ssh_key_saved)) },
                supportingText = note,
                // Pasted, not typed: the keyboard mustn't learn or "correct" it.
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                minLines = 3, maxLines = 6, modifier = Modifier.fillMaxWidth(),
            )
            PasswordField(passphrase, onPassphrase, label = stringResource(R.string.ui_ssh_key_passphrase), imeAction = ImeAction.Done)
        }
        SshAuth.PASSWORD -> {
            PasswordField(
                password, onPassword,
                label = stringResource(if (needsSecret) R.string.ui_ssh_auth_password else R.string.ui_ssh_password_saved),
                supportingText = secretNote,
                imeAction = ImeAction.Done,
            )
        }
    }
}

/**
 * An SSH machine's host and port, as onboarding and Settings → SSH both ask for them: an address
 * keyboard for the host and a number pad for the port, side by side, or stacked once a large font would
 * squeeze "Port" into "Por / t".
 */
@Composable
fun SshAddressFields(
    host: String,
    onHost: (String) -> Unit,
    port: String,
    onPort: (String) -> Unit,
    hostLabel: String,
    portLabel: String,
) {
    val hostField = @Composable { modifier: Modifier ->
        OutlinedTextField(
            host, { onHost(it.trim()) },
            label = { Text(hostLabel) }, singleLine = true, modifier = modifier,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
        )
    }
    val portField = @Composable { modifier: Modifier ->
        OutlinedTextField(
            port, { onPort(it.asciiDigits(5)) },
            label = { Text(portLabel) }, singleLine = true, modifier = modifier,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
        )
    }
    if (LocalDensity.current.fontScale > STACK_ADDRESS_FONT_SCALE) {
        hostField(Modifier.fillMaxWidth())
        portField(Modifier.fillMaxWidth())
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            hostField(Modifier.weight(3f))
            portField(Modifier.weight(1f))
        }
    }
}

/** From this font scale [SshAddressFields] puts the host and the port on a line each. */
private const val STACK_ADDRESS_FONT_SCALE = 1.3f

/** "user@host:port", plus a warning when the machine logs in without authentication. */
fun sshHostSubtitle(resources: Resources, host: SshHost): String =
    "${host.user}@${host.host}:${host.port}".let { address ->
        if (host.authMethod == SshAuth.NONE) resources.getString(R.string.ui_ssh_host_no_auth, address) else address
    }

/** [sshHostSubtitle] in the composition's resources. */
@Composable
@ReadOnlyComposable
fun sshHostSubtitle(host: SshHost): String = sshHostSubtitle(LocalResources.current, host)

/**
 * Whether the editor must ask for a new key or password before saving: always for a new machine, and when
 * switching method, since the vault may hold nothing for the new one. "No authentication" never needs one.
 */
fun sshNeedsSecret(method: SshAuth, saved: SshAuth, isNew: Boolean): Boolean =
    method != SshAuth.NONE && (isNew || method != saved)

/** The text typed for [method]'s own field: the key for KEY, the password for PASSWORD, nothing for NONE. */
fun sshSecretFor(method: SshAuth, privateKey: String, password: String): String = when (method) {
    SshAuth.KEY -> privateKey
    SshAuth.PASSWORD -> password
    SshAuth.NONE -> ""
}

/** Whether the login part of the form is complete: a needed key or password was typed. */
fun sshSecretReady(method: SshAuth, saved: SshAuth, isNew: Boolean, privateKey: String, password: String): Boolean =
    !sshNeedsSecret(method, saved, isNew) || sshSecretFor(method, privateKey, password).isNotBlank()

/** What an SSH editor hands to the repository. Vault arguments follow its rule: null keeps, empty removes. */
data class SshEditorSave(val host: SshHost, val password: String?, val privateKey: String?, val passphrase: String?)

/**
 * The save for [host] (already carrying its chosen method) from the editor's fields. Only the field of the
 * chosen method counts: a password typed before switching to a key is never saved as the key, or the other way.
 */
fun sshEditorSave(host: SshHost, privateKey: String, password: String, passphrase: String): SshEditorSave = when (host.authMethod) {
    // Nothing is sent to a no-auth machine, so nothing for it stays in the vault.
    SshAuth.NONE -> SshEditorSave(host, password = "", privateKey = "", passphrase = "")
    SshAuth.PASSWORD -> SshEditorSave(host, password = password.ifBlank { null }, privateKey = null, passphrase = null)
    // The passphrase belongs to the key: replace it only along with a newly pasted key.
    SshAuth.KEY -> if (privateKey.isBlank()) SshEditorSave(host, null, null, null) else SshEditorSave(host, null, privateKey, passphrase)
}
