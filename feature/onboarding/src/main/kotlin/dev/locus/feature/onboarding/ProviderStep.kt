package dev.locus.feature.onboarding

import dev.locus.core.model.ProviderPreset
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.WrappingStatusLine
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import dev.locus.core.designsystem.RadioRow
import androidx.compose.foundation.layout.Arrangement
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.asString
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.selection.selectableGroup
import dev.locus.core.designsystem.SheetWhen
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import dev.locus.core.llm.RemoteModel
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import dev.locus.core.designsystem.PasswordField
import dev.locus.core.designsystem.LocalNetworkGate
import dev.locus.core.designsystem.LocalNetworkNote
import dev.locus.core.ui.CleartextNote
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.ContinueWithChatGptButton
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.MonoCaption
import dev.locus.core.designsystem.ModelLogo
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.compactCount
import dev.locus.core.llm.ChatGptErrors
import dev.locus.core.ui.AzureFields
import dev.locus.core.ui.CloudCredentialFields
import dev.locus.core.ui.CloudFields
import dev.locus.core.ui.displayName
import dev.locus.core.ui.noteText

/** Pick where the model runs, connect it, and see that it works; the way on is the button below ([ProviderBottom]). */
@Composable
internal fun ColumnScope.ProviderStep(state: OnboardingUiState, viewModel: OnboardingViewModel, localNetwork: LocalNetworkGate) {
    val draft = viewModel.provider
    if (draft != null) {
        ProviderForm(draft.preset, viewModel.providerSave.error, onOther = { viewModel.pickPreset(null) }) {
            if (draft.onDevice) OnDevicePicker(state, viewModel) else RemoteFields(viewModel, localNetwork)
        }
        return
    }
    val provider = state.defaultProvider
    if (provider == null) {
        StepHeading(stringResource(R.string.onboarding_provider_title), stringResource(R.string.onboarding_provider_body))
        PresetList(viewModel.presets, viewModel::pickPreset)
        return
    }
    var adding by rememberSaveable { mutableStateOf(false) }
    StepHeading(stringResource(R.string.onboarding_provider_title_saved), stringResource(R.string.onboarding_provider_quick_start_note))
    val outcome = modelOutcome(state, viewModel)
    ModelSurface(outcome, provider, modelNote(outcome, viewModel), viewModel::testModel, onChange = { viewModel.changeKey(provider) })
    if (state.providers.size > 1) {
        StepGroup(stringResource(R.string.onboarding_provider_your_models)) {
            JoinedList(Modifier.selectableGroup()) {
                state.providers.forEach { p -> piece { SavedProvider(p, p.id == provider.id) { viewModel.useExisting(p.id) } } }
            }
        }
    }
    if (adding) {
        StepGroup(stringResource(R.string.onboarding_provider_add_another)) { PresetList(viewModel.presets, viewModel::pickPreset) }
    } else {
        AddRow(stringResource(R.string.onboarding_provider_add_another), LocusIcons.Sparkle) { adding = true }
    }
}

@Composable
private fun ColumnScope.ProviderForm(preset: ProviderPreset, problem: UiText?, onOther: () -> Unit, fields: @Composable ColumnScope.() -> Unit) {
    val res = LocalResources.current
    StepHeading(preset.displayName(res), preset.noteText(res))
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        if (problem != null) WrappingStatusLine(problem.asString(), Tone.Critical, maxLines = Int.MAX_VALUE)
        fields()
        TextButton(onClick = onOther) { Text(stringResource(R.string.onboarding_provider_other)) }
    }
}

/** The step's one button: save what's typed, or go on with what's saved. Nothing to do yet leaves the list alone. */
@Composable
internal fun ProviderBottom(draft: ProviderDraft?, hasModel: Boolean, saving: Boolean, finishing: Boolean, onSave: (ProviderDraft) -> Unit, onNext: () -> Unit, onQuickStart: () -> Unit) {
    when {
        // "Continue with ChatGPT" is the button until it's signed in.
        draft != null && draft.signsIn && !draft.signedIn -> Unit
        draft != null -> StepBottom {
            MainButton(
                stringResource(R.string.onboarding_provider_save),
                { onSave(draft) },
                Modifier.fillMaxWidth(),
                enabled = draft.canSave,
                busy = saving,
            )
        }
        // With a model, Quick start is the way on; the full setup stays one tap away (docs/design/onboarding-quick-start.md).
        hasModel -> StepBottom {
            JoinedButtons(
                quiet = ButtonSpec(stringResource(R.string.onboarding_action_continue_full_setup), onNext, enabled = !finishing),
                main = ButtonSpec(stringResource(R.string.onboarding_action_quick_start), onQuickStart, busy = finishing),
            )
        }
    }
}

@Composable
private fun ColumnScope.RemoteFields(viewModel: OnboardingViewModel, localNetwork: LocalNetworkGate) {
    val draft = viewModel.provider ?: return
    if (draft.signsIn) {
        ChatGptSignInFields(draft.signedIn, viewModel.chatGptSignIn, onSignIn = viewModel::signInChatGpt, onCancel = viewModel::cancelChatGptSignIn)
        SheetWhen(viewModel.chatGptWelcome) { ChatGptWelcome(onDismiss = viewModel::dismissChatGptWelcome) }
        if (!draft.signedIn) return
    }
    // What a person has to bring comes first: the key, or the address of a server that needs none. A provider's own
    // address is filled in, so it stands last.
    val addressFirst = draft.baseUrl.isBlank() || !draft.preset.requiresKey
    val hasAddress = !draft.signsIn && !draft.azure && draft.cloudForm == null
    if (draft.azure) AzureFields(draft.azureForm, onChange = { f -> viewModel.editProvider { it.withAzure(f) } })
    else if (draft.cloudForm != null) CloudFields(draft.cloudForm, onChange = { f -> viewModel.editProvider { it.withCloud(f) } })
    else if (hasAddress && addressFirst) AddressField(draft.baseUrl, localNetwork) { v -> viewModel.editProvider { it.copy(baseUrl = v.trim()) } }
    KeyField(draft, viewModel::editProvider)
    // Azure's deployment, typed above, is its model; its model list names models, not deployments.
    if (!draft.azure) ModelFields(draft, viewModel.modelList, viewModel.remoteModels, onEdit = viewModel::editProvider, onLoad = { localNetwork.run(draft.baseUrl, viewModel::loadModels) })
    if (hasAddress && !addressFirst) AddressField(draft.baseUrl, localNetwork) { v -> viewModel.editProvider { it.copy(baseUrl = v.trim()) } }
}

@Composable
private fun AddressField(url: String, localNetwork: LocalNetworkGate, onChange: (String) -> Unit) {
    OutlinedTextField(
        url,
        onChange,
        label = { Text(stringResource(R.string.onboarding_provider_base_url)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth(),
    )
    CleartextNote(url)
    LocalNetworkNote(url, localNetwork)
}

@Composable
private fun KeyField(draft: ProviderDraft, onEdit: ((ProviderDraft) -> ProviderDraft) -> Unit) {
    val cloudKind = draft.cloudForm?.kind
    if (cloudKind != null) {
        CloudCredentialFields(
            cloudKind, draft.key, { v -> onEdit { it.copy(key = v.trim()) } }, saved = false, scope = draft.id,
            onServiceAccountProject = { p -> onEdit { d -> d.cloudForm?.takeIf { it.project.isBlank() }?.let { d.withCloud(it.copy(project = p)) } ?: d } },
        )
    } else if (!draft.signsIn && draft.preset.requiresKey) {
        val host = draft.baseUrl.substringAfter("://").substringBefore('/')
        // Trimmed as it's typed or pasted: a key copied with a trailing space or line break fails every request.
        PasswordField(
            draft.key,
            { v -> onEdit { it.copy(key = v.trim()) } },
            label = stringResource(R.string.onboarding_provider_api_key),
            supportingText = if (host.isBlank()) stringResource(R.string.onboarding_provider_key_note_provider) else stringResource(R.string.onboarding_provider_key_note_host, host),
        )
    }
}

@Composable
private fun ColumnScope.ModelFields(draft: ProviderDraft, list: Job, models: List<RemoteModel>, onEdit: ((ProviderDraft) -> ProviderDraft) -> Unit, onLoad: () -> Unit) {
    OutlinedTextField(
        draft.model,
        { v -> onEdit { it.copy(model = v.trim(), contextWindow = null) } },
        label = { Text(stringResource(R.string.onboarding_provider_model)) },
        placeholder = { Text(stringResource(R.string.onboarding_provider_model_placeholder)) },
        singleLine = true,
        supportingText = draft.contextWindow?.let { { Text(stringResource(R.string.onboarding_provider_context_window, compactCount(it.toLong())), style = MonoCaption) } },
        modifier = Modifier.fillMaxWidth(),
    )
    TextButton(onClick = onLoad, enabled = draft.canListModels && !list.running) { Text(stringResource(R.string.onboarding_provider_load_models)) }
    JobStatus(list, stringResource(R.string.onboarding_shared_loading))
    ModelChoices(models, draft.model) { m -> onEdit { it.copy(model = m.id, contextWindow = m.contextWindow) } }
}

/** The provider's models, those matching what's typed in the model field first ([selected]); a tap picks one. */
@Composable
private fun ModelChoices(models: List<RemoteModel>, selected: String, onPick: (RemoteModel) -> Unit) {
    if (models.isEmpty()) return
    val matches = models.filter { selected.isBlank() || it.id.contains(selected, true) || it.displayName.contains(selected, true) }
        .ifEmpty { models }
        .take(MODELS_SHOWN)
    JoinedList(Modifier.selectableGroup()) {
        matches.forEach { m ->
            piece {
                val context = m.contextWindow?.let { stringResource(R.string.onboarding_provider_context, compactCount(it.toLong())) }
                RadioRow(
                    m.displayName, selected == m.id, { onPick(m) },
                    subtitle = listOfNotNull(m.id.takeIf { it != m.displayName }, context).joinToString(" · ").ifEmpty { null },
                    leading = { ModelLogo(m.id) },
                    subtitleMaxLines = 2,
                    titleMaxLines = 2,
                )
            }
        }
    }
}

private const val MODELS_SHOWN = 30

/** "Continue with ChatGPT" in place of an API key; once signed in, the plan's models load below. */
@Composable
private fun ChatGptSignInFields(signedIn: Boolean, signIn: Job, onSignIn: () -> Unit, onCancel: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    if (signedIn) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            JobStatus(signIn, "", Modifier.weight(1f))
            TextButton(onClick = { uriHandler.openUri(ChatGptErrors.USAGE_URL) }) { Text(stringResource(R.string.onboarding_provider_chatgpt_manage_usage)) }
        }
    } else {
        SupportingText(stringResource(R.string.onboarding_provider_chatgpt_note))
        ContinueWithChatGptButton(onClick = onSignIn, busy = signIn.running)
        Row(verticalAlignment = Alignment.CenterVertically) {
            JobStatus(signIn, stringResource(R.string.onboarding_provider_chatgpt_finish_sign_in), Modifier.weight(1f))
            if (signIn.running) TextButton(onClick = onCancel) { Text(stringResource(R.string.onboarding_shared_cancel)) }
        }
    }
}

@Composable
private fun ChatGptWelcome(onDismiss: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    LocusSheet(
        title = stringResource(R.string.onboarding_provider_chatgpt_welcome_title),
        subtitle = stringResource(R.string.onboarding_provider_chatgpt_welcome_body),
        onDismiss = onDismiss,
        action = stringResource(R.string.onboarding_provider_chatgpt_welcome_action),
        onAction = onDismiss,
    ) {
        TextButton(onClick = { uriHandler.openUri(ChatGptErrors.USAGE_URL) }) { Text(stringResource(R.string.onboarding_provider_chatgpt_manage_usage)) }
    }
}
