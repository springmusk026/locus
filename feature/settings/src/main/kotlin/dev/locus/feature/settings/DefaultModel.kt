package dev.locus.feature.settings

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.RadioRow
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.directedBy
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelNames
import dev.locus.core.model.ProviderConfig
import dev.locus.core.ondevice.ModelState
import dev.locus.core.ui.providerName

/**
 * The hub's one main surface: the model new chats use, and the button that changes it. When that model can't answer (no
 * key, signed out) the surface says so in amber, and its button goes where that is fixed.
 */
@Composable
internal fun DefaultModelCard(state: SettingsUiState, onChange: () -> Unit, onProvider: (String?) -> Unit) {
    val row = state.providers.firstOrNull { it.isDefault }
    val provider = row?.config
    val problem = row?.let { providerProblem(it) }
    when {
        state.loading -> ModelSurface(stringResource(R.string.settings_hub_loading))
        state.providers.isEmpty() -> ModelSurface(stringResource(R.string.settings_hub_no_model)) {
            MainButton(stringResource(R.string.settings_models_add_provider), { onProvider(null) }, it, icon = LocusIcons.Add)
        }
        provider != null && problem != null -> StateSurface(Tone.Caution) {
            StateHeader(problem, Tone.Caution, label = stringResource(R.string.settings_hub_new_chats_use), icon = LocusIcons.Key)
            MainButton(
                stringResource(
                    when {
                        provider.addressUnconfirmed -> R.string.settings_models_pill_check_address
                        provider.signsIn -> R.string.settings_hub_sign_in
                        else -> R.string.settings_hub_add_key
                    },
                ),
                { onProvider(provider.id) },
                Modifier.fillMaxWidth().padding(top = Spacing.xl),
            )
        }
        else -> ModelSurface(provider?.model?.takeIf { it.isNotBlank() }?.let(state::modelName) ?: stringResource(R.string.settings_hub_no_model), provider) {
            MainButton(stringResource(R.string.settings_hub_change_model), onChange, it)
        }
    }
}

/** An on-device model by its own name, any other as the model menus write it. */
private fun SettingsUiState.modelName(id: String): String =
    onDeviceModels.firstOrNull { it.first.id == id }?.first?.name ?: ggufModels.firstOrNull { it.model.id == id }?.model?.name ?: ModelNames.display(id)

@Composable
private fun ModelSurface(name: String, provider: ProviderConfig? = null, button: @Composable (Modifier) -> Unit = {}) = StateSurface(Tone.Brand) {
    Text(stringResource(R.string.settings_hub_new_chats_use), style = LocusType.label, color = MaterialTheme.colorScheme.onPrimaryContainer)
    Text(name, Modifier.padding(top = Spacing.xs).semantics { heading() }, style = LocusType.bigValue.directedBy(name), color = MaterialTheme.colorScheme.onPrimaryContainer)
    if (provider != null) {
        Row(Modifier.padding(top = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            // The model's own logo where it has one (Claude's star), as this is about the model.
            ProviderBadge(provider.name, provider.baseUrl, provider.format == ApiFormat.ON_DEVICE, size = IconSize.large, model = provider.model)
            Text(providerName(provider.name), Modifier.padding(start = Spacing.sm), style = LocusType.rowTitle, color = MaterialTheme.colorScheme.onPrimaryContainer)
        }
    }
    button(Modifier.fillMaxWidth().padding(top = Spacing.xl))
}

/** Makes provider id's model, with its context window, the one new chats use. */
internal typealias SetDefaultModel = (id: String, model: String, window: Int?, onDone: SaveResult) -> Unit

/** Another provider or model for new chats. */
@Composable
internal fun DefaultModelSheet(
    state: SettingsUiState,
    onListModels: (ProviderConfig, String?, (Result<List<RemoteModel>>) -> Unit) -> Unit,
    onSave: SetDefaultModel,
    onDismiss: () -> Unit,
) {
    val current = state.providers.firstOrNull { it.isDefault }?.config
    // Kept through a rotation, a fold or a window resize, as the open sheet is.
    var id by rememberSaveable { mutableStateOf(current?.id ?: state.providers.firstOrNull()?.config?.id) }
    var model by rememberSaveable { mutableStateOf(state.providers.firstOrNull { it.config.id == id }?.config?.model.orEmpty()) }
    var window by rememberSaveable { mutableStateOf(state.providers.firstOrNull { it.config.id == id }?.config?.contextWindow?.toString().orEmpty()) }
    var problem by remember { mutableStateOf<UiText?>(null) }
    val provider = state.providers.firstOrNull { it.config.id == id }?.config
    val changed = id != current?.id || model != provider?.model
    LocusSheet(
        title = stringResource(R.string.settings_hub_change_model),
        subtitle = stringResource(R.string.settings_hub_change_model_note),
        onDismiss = onDismiss,
        action = stringResource(R.string.settings_hub_use_model),
        actionEnabled = provider != null && !provider.addressUnconfirmed && model.isNotBlank() && changed,
        unsavedChanges = changed,
        problem = problem?.asString(),
        onAction = {
            problem = null
            provider?.let { p -> onSave(p.id, model, window.toIntOrNull()) { problem = it } }
        },
    ) {
        JoinedList {
            state.providers.forEach { row ->
                val p = row.config
                piece {
                    RadioRow(
                        title = providerName(p.name),
                        selected = id == p.id,
                        onSelect = { if (id != p.id) { id = p.id; model = p.model; window = p.contextWindow?.toString().orEmpty() } },
                        subtitle = providerProblem(row) ?: p.model.takeIf { it.isNotBlank() }?.let(state::modelName) ?: stringResource(R.string.settings_models_not_set),
                        leading = { ProviderBadge(p.name, p.baseUrl, p.format == ApiFormat.ON_DEVICE, size = IconSize.tile, model = p.model) },
                        // Its address is confirmed in its form, where it's seen; choosing it here would do that blindly.
                        enabled = !p.addressUnconfirmed,
                        titleMaxLines = 2,
                        subtitleMaxLines = 2,
                    )
                }
            }
        }
        when {
            provider == null -> Unit
            // On the phone the window is the model's own, as in the provider's form.
            provider.format == ApiFormat.ON_DEVICE -> OnDeviceChoices(state, model) { picked ->
                model = picked
                window = state.ggufModels.firstOrNull { it.model.id == picked }?.model?.contextTokens?.toString().orEmpty()
            }
            else -> ModelField(
                model = model,
                onModel = { m, listed -> window = windowAfterModel(window, model, m, listed); model = m },
                canLoad = true,
                load = { callback -> loadPickerModels(provider, onListModels, callback) },
                reloadKey = provider.id,
            )
        }
    }
}

/** The models already on the phone; getting more is Models and network → On-device models. */
@Composable
private fun OnDeviceChoices(state: SettingsUiState, selected: String, onSelect: (String) -> Unit) {
    val ready = state.onDeviceModels.filter { it.second == ModelState.Ready }.map { it.first.id to it.first.name } +
        state.ggufModels.filterNot { it.tooLarge }.map { it.model.id to it.model.name }
    JoinedList { ready.forEach { (id, name) -> piece { RadioRow(name, selected == id, { onSelect(id) }, titleMaxLines = 2) } } }
}
