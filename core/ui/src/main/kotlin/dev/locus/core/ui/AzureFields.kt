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
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.Spacing
import dev.locus.core.model.AzureEndpoint
import dev.locus.core.model.AzureForm

/**
 * The Azure OpenAI fields, in place of an address and a model id (Settings → Models and onboarding): the resource
 * name or endpoint, and the deployment name. Pasting a legacy deployment URL fills both ([AzureForm.withEndpoint]).
 * An empty field says so only after it was typed in; a wrong value says what's wrong as soon as it's there. Under a
 * resource name, the address requests go to.
 */
@Composable
fun AzureFields(form: AzureForm, onChange: (AzureForm) -> Unit, modifier: Modifier = Modifier) {
    // A field filled in when the editor opened (a saved provider) counts as typed in.
    var endpointTouched by rememberSaveable { mutableStateOf(form.endpoint.isNotEmpty()) }
    var deploymentTouched by rememberSaveable { mutableStateOf(form.deployment.isNotEmpty()) }
    val endpointError = form.endpointProblem?.takeIf { endpointTouched || it != AzureEndpoint.Problem.EMPTY }
    val deploymentError = form.deploymentProblem?.takeIf { deploymentTouched || it != AzureForm.DeploymentProblem.EMPTY }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        OutlinedTextField(
            form.endpoint,
            { endpointTouched = true; onChange(form.withEndpoint(it.trim())) },
            label = { Text(stringResource(R.string.ui_azure_endpoint)) },
            singleLine = true,
            isError = endpointError != null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            supportingText = {
                val v1 = form.parsed?.baseUrl
                when {
                    endpointError != null -> Text(stringResource(endpointError.textRes()), color = Locus.colors.critical)
                    v1 != null && v1 != form.endpoint -> Text(stringResource(R.string.ui_azure_endpoint_sends_to, v1))
                    else -> Text(stringResource(R.string.ui_azure_endpoint_hint))
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            form.deployment,
            { deploymentTouched = true; onChange(form.copy(deployment = it.trim())) },
            label = { Text(stringResource(R.string.ui_azure_deployment)) },
            singleLine = true,
            isError = deploymentError != null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
            supportingText = {
                if (deploymentError != null) {
                    Text(stringResource(deploymentError.textRes()), color = Locus.colors.critical)
                } else {
                    Text(stringResource(R.string.ui_azure_deployment_hint))
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun AzureEndpoint.Problem.textRes(): Int = when (this) {
    AzureEndpoint.Problem.EMPTY -> R.string.ui_azure_endpoint_empty
    AzureEndpoint.Problem.NOT_HTTPS -> R.string.ui_azure_endpoint_http
    AzureEndpoint.Problem.NOT_AZURE -> R.string.ui_azure_endpoint_invalid
}

private fun AzureForm.DeploymentProblem.textRes(): Int = when (this) {
    AzureForm.DeploymentProblem.EMPTY -> R.string.ui_azure_deployment_empty
    AzureForm.DeploymentProblem.INVALID -> R.string.ui_azure_deployment_invalid
}
