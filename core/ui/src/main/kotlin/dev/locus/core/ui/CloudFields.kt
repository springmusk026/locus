package dev.locus.core.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import dev.locus.core.designsystem.ChoiceRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.PasswordField
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.rememberTypedSecret
import dev.locus.core.model.CloudForm
import dev.locus.core.model.CloudKind
import dev.locus.core.model.CloudSecrets
import dev.locus.core.model.VertexForm

/**
 * Where a Claude-on-a-cloud provider sends requests, in place of an address (Settings → Models and onboarding):
 * Bedrock's AWS region, or Vertex's project ID and location. An empty field says so only after it was typed in; a
 * wrong value says what's wrong at once. Under a valid form, the address requests go to.
 */
@Composable
fun CloudFields(form: CloudForm, onChange: (CloudForm) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        if (form.kind == CloudKind.BEDROCK) {
            val problem = form.bedrock.problem
            CloudTextField(
                form.region, { onChange(form.copy(region = it.trim().lowercase())) }, R.string.ui_cloud_region,
                error = problem?.let { if (it == dev.locus.core.model.BedrockForm.Problem.EMPTY) R.string.ui_cloud_region_empty else R.string.ui_cloud_region_invalid },
                hint = R.string.ui_cloud_region_hint, sendsTo = form.baseUrl,
            )
        } else {
            CloudTextField(
                form.project, { onChange(form.copy(project = it.trim())) }, R.string.ui_cloud_project,
                error = form.vertex.projectProblem?.let { if (it == VertexForm.Problem.EMPTY) R.string.ui_cloud_project_empty else R.string.ui_cloud_project_invalid },
                hint = R.string.ui_cloud_project_hint, sendsTo = "",
            )
            CloudTextField(
                form.location, { onChange(form.copy(location = it.trim().lowercase())) }, R.string.ui_cloud_location,
                error = form.vertex.locationProblem?.let { if (it == VertexForm.Problem.EMPTY) R.string.ui_cloud_location_empty else R.string.ui_cloud_location_invalid },
                hint = R.string.ui_cloud_location_hint, sendsTo = form.baseUrl,
            )
        }
    }
}

/** A cloud form's text field; [error] shows once the field was typed in, or at once for a wrong (not empty) value. */
@Composable
private fun CloudTextField(value: String, onValue: (String) -> Unit, label: Int, error: Int?, hint: Int, sendsTo: String) {
    var touched by rememberSaveable { mutableStateOf(value.isNotEmpty()) }
    val shown = error?.takeIf { touched || value.isNotEmpty() }
    OutlinedTextField(
        value,
        { touched = true; onValue(it) },
        label = { Text(stringResource(label)) },
        singleLine = true,
        isError = shown != null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
        supportingText = {
            when {
                shown != null -> Text(stringResource(shown), color = Locus.colors.critical)
                sendsTo.isNotEmpty() -> Text(stringResource(R.string.ui_cloud_sends_to, sendsTo))
                else -> Text(stringResource(hint))
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * The credential of a Claude-on-a-cloud provider, in place of the API key field. [key] is what will be saved in the
 * provider's encrypted secret and [onKey] sets it: Bedrock takes a Bedrock API key, or AWS access keys (an access key
 * ID, a secret access key and, for temporary keys, a session token) stored together ([CloudSecrets.awsKeys]); Vertex
 * takes a service-account key file's JSON, or an access token. [saved]: the provider already has one, kept while
 * nothing is typed. [scope] names the typed secrets (the provider's id). [onServiceAccountProject] gets the project ID
 * of a pasted service-account key, for a blank project field.
 */
@Composable
fun CloudCredentialFields(
    kind: CloudKind,
    key: String,
    onKey: (String) -> Unit,
    saved: Boolean,
    scope: String,
    onServiceAccountProject: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        if (kind == CloudKind.VERTEX) {
            val problem = CloudSecrets.vertexKeyProblem(key)
            PasswordField(
                key,
                { typed ->
                    // A pasted access token loses any line break it wrapped at; a key file is kept as pasted.
                    val v = CloudSecrets.vertexCredential(typed)
                    onKey(v)
                    CloudSecrets.serviceAccountProject(v)?.let(onServiceAccountProject)
                },
                label = stringResource(if (saved) R.string.ui_cloud_vertex_key_saved else R.string.ui_cloud_vertex_key),
                supportingText = stringResource(problem?.textRes() ?: R.string.ui_cloud_vertex_key_hint),
                isError = problem != null,
                autofill = false,
            )
        } else {
            BedrockCredentialFields(key, onKey, saved, scope)
        }
    }
}

@Composable
private fun BedrockCredentialFields(key: String, onKey: (String) -> Unit, saved: Boolean, scope: String) {
    var accessKeys by rememberSaveable { mutableStateOf(CloudSecrets.isAwsKeys(key)) }
    var keyId by rememberSaveable { mutableStateOf("") }
    var secret by rememberTypedSecret("bedrock-secret:$scope")
    var token by rememberTypedSecret("bedrock-token:$scope")
    // Both parts, or nothing typed (the saved credential stays).
    val combine = { id: String, s: String, t: String -> onKey(if (id.isBlank() || s.isBlank()) "" else CloudSecrets.awsKeys(id, s, t)) }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        ChoiceRow(
            stringResource(R.string.ui_auth_method),
            listOf(stringResource(R.string.ui_cloud_bedrock_api_key), stringResource(R.string.ui_cloud_bedrock_access_keys)),
            selected = if (accessKeys) 1 else 0,
            onSelect = { i ->
                accessKeys = i == 1
                if (accessKeys) combine(keyId, secret, token) else onKey("")
            },
        )
        if (accessKeys) {
            AccessKeyFields(
                keyId, { keyId = CloudSecrets.cleanCredential(it); combine(keyId, secret, token) },
                secret, { secret = CloudSecrets.cleanCredential(it); combine(keyId, secret, token) },
                token, { token = CloudSecrets.cleanCredential(it); combine(keyId, secret, token) },
                saved,
            )
        } else {
            PasswordField(
                key,
                { onKey(CloudSecrets.cleanCredential(it)) },
                label = stringResource(if (saved) R.string.ui_cloud_bedrock_api_key_saved else R.string.ui_cloud_bedrock_api_key),
                supportingText = stringResource(R.string.ui_cloud_bedrock_api_key_hint),
                autofill = false,
            )
        }
    }
}

/** AWS access keys: the key ID, the secret access key and, for temporary keys, the session token. */
@Composable
private fun AccessKeyFields(
    keyId: String,
    onKeyId: (String) -> Unit,
    secret: String,
    onSecret: (String) -> Unit,
    token: String,
    onToken: (String) -> Unit,
    saved: Boolean,
) {
    val partial = keyId.isBlank() != secret.isBlank()
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        OutlinedTextField(
            keyId,
            onKeyId,
            label = { Text(stringResource(R.string.ui_cloud_access_key_id)) },
            singleLine = true,
            isError = partial && keyId.isBlank(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
            supportingText = { Text(stringResource(if (saved) R.string.ui_cloud_access_keys_saved_hint else R.string.ui_cloud_access_keys_hint)) },
            modifier = Modifier.fillMaxWidth(),
        )
        PasswordField(
            secret,
            onSecret,
            label = stringResource(R.string.ui_cloud_secret_access_key),
            isError = partial && secret.isBlank(),
            supportingText = if (partial) stringResource(R.string.ui_cloud_access_keys_incomplete) else null,
            autofill = false,
        )
        PasswordField(
            token,
            onToken,
            label = stringResource(R.string.ui_cloud_session_token),
            supportingText = stringResource(R.string.ui_cloud_session_token_hint),
            autofill = false,
        )
    }
}

private fun CloudSecrets.VertexKeyProblem.textRes(): Int = when (this) {
    CloudSecrets.VertexKeyProblem.NOT_JSON -> R.string.ui_cloud_vertex_key_not_json
    CloudSecrets.VertexKeyProblem.NOT_SERVICE_ACCOUNT -> R.string.ui_cloud_vertex_key_not_service_account
    CloudSecrets.VertexKeyProblem.INCOMPLETE -> R.string.ui_cloud_vertex_key_incomplete
    CloudSecrets.VertexKeyProblem.FOREIGN_TOKEN_URI -> R.string.ui_cloud_vertex_key_foreign_token_uri
}
