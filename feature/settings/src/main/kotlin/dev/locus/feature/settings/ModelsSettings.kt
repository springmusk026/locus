package dev.locus.feature.settings

import androidx.compose.ui.text.input.ImeAction
import dev.locus.core.designsystem.ChoiceChips
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SheetPages
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.model.asciiDigits
import android.content.res.Resources
import dev.locus.core.ui.descriptionText
import dev.locus.core.ui.text
import dev.locus.feature.settings.ondevice.text
import dev.locus.core.designsystem.rememberTypedSecret
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.PasswordField
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.LocalNetworkNote
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.isLargeFont
import dev.locus.core.designsystem.labelRes
import dev.locus.core.designsystem.meterFraction
import dev.locus.core.designsystem.rememberLocalNetworkGate
import dev.locus.core.designsystem.compactCount
import dev.locus.core.designsystem.ModelLogo
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import dev.locus.core.designsystem.ProseField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.locus.core.data.network.NetworkSecretEdits
import dev.locus.core.data.network.SavedNetworkSecrets
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusPill
import dev.locus.core.designsystem.Tone
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.FallbackChain
import dev.locus.core.model.FastMode
import dev.locus.core.model.ModelRef
import dev.locus.core.model.NetworkDefaults
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderPreset
import dev.locus.core.model.ProviderPresets
import dev.locus.core.model.AzureForm
import dev.locus.core.ui.AzureFields
import dev.locus.core.ui.CleartextNote
import dev.locus.core.designsystem.rememberTypedDraft
import dev.locus.core.ui.CloudCredentialFields
import dev.locus.core.ui.CloudFields
import dev.locus.core.model.CloudForm
import dev.locus.core.ondevice.MemoryGate
import dev.locus.core.ondevice.ModelState
import dev.locus.core.ondevice.OnDeviceModel
import dev.locus.core.ui.displayName
import dev.locus.core.ui.noteText
import dev.locus.core.ui.UsageLimitsRow
import dev.locus.core.ui.providerName
import java.net.URI
import java.text.NumberFormat
import java.util.UUID
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.radioChoice
import dev.locus.core.designsystem.RowRadio
import dev.locus.core.designsystem.RadioRow

/** Model providers (cloud and on-device), the default, backup models, and on-device model storage. */
@Composable
internal fun ModelsSettings(
    state: SettingsUiState,
    onBack: () -> Unit,
    onSaveProvider: (ProviderConfig, String?, NetworkSecretEdits, String?, SaveResult) -> Unit,
    onDeleteProvider: (String) -> Unit,
    onSetDefault: (String) -> Unit,
    onModelAction: (String, String) -> Unit,
    onListModels: (ProviderConfig, String?, (Result<List<RemoteModel>>) -> Unit) -> Unit,
    chatGpt: ChatGptActions = ChatGptActions.None,
    onSetModelCatalog: (Boolean) -> Unit = {},
    onSetFallbacks: (List<ModelRef>) -> Unit = {},
    onOpenOnDeviceModels: () -> Unit = {},
    onApproveDraft: (DraftApproval, SaveResult) -> Unit = { _, _ -> },
    onDiscardDraft: (String) -> Unit = {},
    /** A draft to open at once (the chat card's Review); [onDraftOpened] clears the request. */
    openDraft: String? = null,
    onDraftOpened: () -> Unit = {},
    /** The effort offer (docs/design/cost.md#effort): move provider id to the model's own effort, or keep High. */
    onUseModelEffort: (String) -> Unit = {},
    onKeepEffort: (String) -> Unit = {},
    /** Each provider's "Models in the picker" (docs/design/model-picker.md). */
    pickerModels: PickerModelsState = PickerModelsState(),
    pickerActions: PickerModelsActions = PickerModelsActions.None,
    /** The Agents screen: coding agents are picked per chat, not set here (docs/design/unified-agent-chats.md). */
    onOpenAgents: (() -> Unit)? = null,
    /** Each saved provider's Test connection (docs/design/test-connection.md), and how to run it. */
    connectionTests: ConnectionTests = ConnectionTests(),
    connectionTestActions: ConnectionTestActions = ConnectionTestActions.None,
    /** A retirement warning's Switch (docs/design/model-retirements.md): the only path that changes a retiring model. */
    onSwitchRetiring: (RetiringModel) -> Unit = {},
    /** Helper model and extras, and Network, which are opened from here. */
    onOpen: (SettingsPage) -> Unit = {},
    /** A provider whose form is open from the start, by id; empty for the choice of a new one. */
    openProvider: String? = null,
) {
    var editing by rememberSaveable(stateSaver = EditingSaver) { mutableStateOf(openProvider?.let { id -> openedEditing(state, id) }) }
    LaunchedEffect(openDraft, state.providerDrafts) {
        if (openDraft != null && state.providerDrafts.any { it.draft.id == openDraft }) {
            editing = Editing.Draft(openDraft)
            onDraftOpened()
        } else if (openDraft != null && !state.loading) {
            onDraftOpened()
        }
    }

    SettingsPageScaffold(stringResource(R.string.settings_models_title), onBack, ready = !state.loading) {
        // Until the providers are read, a spinner rather than an empty "Add a provider" that jumps when they arrive.
        if (state.loading) {
            item { LoadingState(Modifier.fillParentMaxSize()) }
            return@SettingsPageScaffold
        }
        // Providers still on the old "high" default, where the model's own effort is lower: one offer each.
        state.providers.filter { it.offersModelDefault && it.modelEffort != null }.forEach { row ->
            item(key = "effort-offer-${row.config.id}") {
                EffortOfferBanner(
                    title = stringResource(R.string.settings_models_effort_offer_title_named, row.config.name),
                    modelEffort = row.modelEffort!!,
                    onUse = { onUseModelEffort(row.config.id) },
                    onKeep = { onKeepEffort(row.config.id) },
                    modifier = Modifier.padding(top = Spacing.sm),
                )
            }
        }
        item { SectionLabel(stringResource(R.string.settings_models_providers_section), Modifier.setting(Setting.Providers), large = true) }
        item {
            JoinedList {
                state.providers.forEach { row ->
                    piece {
                        // Beside a large name the state was cut; there it stands under the model.
                        val large = isLargeFont()
                        val state = providerState(row)
                        ListRow(
                            title = providerName(row.config.name),
                            modifier = Modifier.settingAnchor(Setting.provider(row.config.id)),
                            subtitle = row.config.model.takeIf { it.isNotBlank() }?.let { dev.locus.core.model.ModelNames.display(it) } ?: stringResource(R.string.settings_models_not_set),
                            subtitleMaxLines = if (large) 2 else 1,
                            titleMaxLines = 2,
                            onClick = { editing = row.editing() },
                            // The provider's own mark, the same on every screen; the model is named in the subtitle.
                            leading = { ProviderBadge(row.config.name, row.config.baseUrl, row.config.format == ApiFormat.ON_DEVICE, size = IconSize.tile) },
                            trailing = if (state == null || large) null else ({ state() }),
                            meta = state.takeIf { large },
                        )
                    }
                }
                // Drafts the agent proposed: listed with the providers, inert until reviewed.
                state.providerDrafts.forEach { row ->
                    piece { ProviderDraftListRow(row) { editing = Editing.Draft(row.draft.id) } }
                }
                piece { Box(Modifier.setting(Setting.AddProvider)) { AddRow(stringResource(R.string.settings_models_add_provider)) { editing = Editing.PickPreset } } }
            }
        }
        // A default model its maker retires: one warning per provider, right under them.
        state.retirements.defaults.forEach { notice ->
            item(key = "retiring-${notice.provider.id}") {
                DefaultModelRetirement(notice, onSwitch = {
                    // A test result was for the old model, as after a save in the editor.
                    connectionTestActions.clear(it.provider.id)
                    onSwitchRetiring(it)
                })
            }
        }
        item {
            SectionNote(
                stringResource(if (state.providerDrafts.isNotEmpty()) R.string.settings_models_providers_note_drafts else R.string.settings_models_providers_note),
                NotePadding,
            )
        }
        // What's left of balances and plans, one tap from where providers are set up (docs/design/usage-limits.md).
        item { UsageLimitsRow(Modifier.padding(top = Spacing.lg).setting(Setting.UsageLimits)) }
        // Coding agents aren't a default model: each chat picks one in its model sheet.
        if (onOpenAgents != null) {
            item {
                JoinedList(Modifier.padding(top = Spacing.lg)) {
                    piece {
                        ListRow(
                            title = stringResource(R.string.settings_models_agents_title),
                            modifier = Modifier.setting(Setting.CodingAgents),
                            subtitle = stringResource(R.string.settings_models_agents_note),
                            subtitleMaxLines = 3,
                            onClick = onOpenAgents,
                            leading = { IconTile(LocusIcons.Terminal) },
                            trailing = { RowChevron() },
                        )
                    }
                }
            }
        }

        item {
            JoinedList(Modifier.padding(top = Spacing.lg)) {
                PagesUnderModels.forEach { page ->
                    piece {
                        ListRow(
                            title = stringResource(page.title),
                            subtitle = if (page == SettingsPage.Extras) extrasSummary(state) else networkSummary(LocalResources.current, state.network),
                            titleMaxLines = 2,
                            subtitleMaxLines = 4,
                            onClick = { onOpen(page) },
                            leading = { IconTile(page.icon) },
                            trailing = { RowChevron() },
                        )
                    }
                }
            }
        }

        if (state.providers.any { it.config.format != ApiFormat.ON_DEVICE }) {
            item { SectionLabel(stringResource(R.string.settings_models_backup_section), Modifier.setting(Setting.BackupModels), large = true) }
            item {
                BackupModels(
                    chain = state.fallbackModels,
                    providers = state.providers.map { it.config },
                    onChange = onSetFallbacks,
                    onAdd = { editing = Editing.AddFallback },
                )
            }
            state.retirements.backups.forEach { notice ->
                item(key = "retiring-backup-${(notice.slot as ModelSlot.Backup).index}") { BackupModelRetirement(notice, onSwitch = onSwitchRetiring) }
            }
            item {
                SectionNote(
                    stringResource(R.string.settings_models_backup_note),
                    NotePadding,
                )
            }
            // Projects and chats can narrow the list (docs/design/fallbacks.md, "Per project and chat").
            item { SectionNote(backupScopeNote(LocalResources.current, state.backupScopes), NotePadding) }
        }

        item { SectionLabel(stringResource(R.string.settings_models_details_section), large = true) }
        item {
            JoinedList {
                piece {
                    SwitchRow(
                        title = stringResource(R.string.settings_models_catalog_title),
                        modifier = Modifier.setting(Setting.ModelDetails),
                        checked = state.modelCatalog,
                        onCheckedChange = onSetModelCatalog,
                        subtitle = stringResource(R.string.settings_models_catalog_subtitle),
                        icon = LocusIcons.Library,
                    )
                }
            }
        }
        item {
            SectionNote(
                stringResource(R.string.settings_models_catalog_note),
                NotePadding,
            )
        }

        item { SectionLabel(stringResource(R.string.settings_models_phone_section), large = true) }
        item {
            JoinedList {
                piece {
                    val installed = state.onDeviceModels.count { it.second == ModelState.Ready } + state.ggufModels.size
                    val used = state.onDeviceModels.filter { it.second == ModelState.Ready }.sumOf { it.first.sizeBytes } + state.ggufModels.sumOf { it.model.sizeBytes }
                    val downloading = state.onDeviceModels.count { it.second is ModelState.Downloading }
                    ListRow(
                        title = stringResource(R.string.settings_models_on_device_title),
                        modifier = Modifier.setting(Setting.OnDeviceModels),
                        subtitle = summaryJoin(
                            listOfNotNull(
                                if (installed == 0) stringResource(R.string.settings_models_none_installed) else pluralStringResource(R.plurals.settings_models_installed, installed, installed, gb(used)),
                                if (downloading > 0) pluralStringResource(R.plurals.settings_models_downloading, downloading, downloading) else null,
                            ),
                        ),
                        onClick = onOpenOnDeviceModels,
                        leading = { IconTile(LocusIcons.Phone) },
                        trailing = { dev.locus.core.designsystem.RowChevron() },
                    )
                }
            }
        }
    }

    val draft = (editing as? Editing.Draft)?.let { e -> state.providerDrafts.firstOrNull { it.draft.id == e.id } }
    // Approved or discarded elsewhere (or dropped by the seal) while open: nothing left to review.
    if (editing is Editing.Draft && draft == null) LaunchedEffect(editing) { editing = null }
    SheetFor(draft) { row ->
        ProviderDraftSheet(
            row = row,
            onTest = onListModels,
            onApprove = { approval, done -> onApproveDraft(approval) { problem -> if (problem == null) editing = null else done(problem) } },
            onDiscard = { onDiscardDraft(row.draft.id); editing = null },
            onDismiss = { editing = null },
        )
    }
    // A picked preset turns into its provider's form in the same sheet.
    SheetPages(editing?.takeIf { it !is Editing.Draft }?.let { OpenEditor(it, state, connectionTests) }, page = { it.editing.javaClass.name }) { (e, state, connectionTests) ->
        when (e) {
            Editing.PickPreset -> PresetPicker(
                onPick = { preset ->
                    editing = Editing.Provider(
                        ProviderConfig(UUID.randomUUID().toString(), preset.name, preset.format, preset.baseUrl, preset.model, requiresKey = preset.requiresKey),
                        isNew = true,
                        hasKey = false,
                        isDefault = state.providers.isEmpty(),
                    )
                },
                onDismiss = { editing = null },
                chatGptPlan = chatGpt.planOffered,
            )
            Editing.AddFallback -> FallbackPicker(
                providers = state.providers.map { it.config }.filter { it.format != ApiFormat.ON_DEVICE },
                onListModels = onListModels,
                onAdd = { ref ->
                    onSetFallbacks(FallbackChain.add(state.fallbackModels, ref))
                    editing = null
                },
                onDismiss = { editing = null },
            )
            // Reviewed in a sheet of its own, above.
            is Editing.Draft -> Unit
            is Editing.Provider -> ProviderEditor(
                editing = e,
                // Read live, so Keep High or the move (here or on the page) hides the offer at once.
                effortOffer = state.providers.firstOrNull { it.config.id == e.config.id }?.takeIf { it.offersModelDefault }?.modelEffort,
                onUseModelEffort = { onUseModelEffort(e.config.id) },
                onKeepEffort = { onKeepEffort(e.config.id) },
                chatGptSignedIn = e.config.id in state.chatGptAccounts,
                chatGptEmail = state.chatGptAccounts[e.config.id],
                chatGpt = chatGpt,
                onDeviceModels = state.onDeviceModels,
                ggufModels = state.ggufModels,
                pausedBytes = state.pausedBytes,
                ramWarnings = state.onDeviceModels.associate { (m, _) -> m.id to state.ramWarning(LocalResources.current, m) },
                onModelAction = onModelAction,
                onListModels = onListModels,
                pickerModels = pickerModels,
                pickerActions = pickerActions,
                networkDefaults = state.network,
                networkSecrets = state.networkSecrets,
                connectionTest = ConnectionTestUi(connectionTests.of(e.config.id), connectionTests.offline) { connectionTestActions.run(e.config.id) },
                onSave = { config, key, network, backupKeys, done ->
                    // A test result was for the settings and key before this save.
                    connectionTestActions.clear(config.id)
                    // Open until it's saved, so nothing typed is lost when it can't be.
                    onSaveProvider(config, key, network, backupKeys) { problem -> if (problem == null) editing = null else done(problem) }
                },
                onDelete = {
                    connectionTestActions.clear(e.config.id)
                    onDeleteProvider(e.config.id)
                    editing = null
                },
                onMakeDefault = {
                    onSetDefault(e.config.id)
                    // The form stays, with what was typed in it.
                    editing = e.copy(isDefault = true)
                },
                isLast = state.providers.none { it.config.id != e.config.id },
                onDismiss = {
                    // A ChatGPT sign-in for a provider that was never saved would be left behind otherwise.
                    if (e.isNew && e.config.signsIn) chatGpt.discard(e.config.id)
                    editing = null
                },
            )
        }
    }
}

/** What a provider's row says at its end: what it lacks, or that it is the default; null when there is nothing to say. */
private fun providerState(row: ProviderRow): (@Composable () -> Unit)? {
    val (text, tone) = when {
        row.config.addressUnconfirmed -> R.string.settings_models_pill_check_address to Tone.Caution
        row.config.signsIn && !row.hasKey -> R.string.settings_models_pill_signed_out to Tone.Caution
        row.config.requiresKey && !row.hasKey -> R.string.settings_models_pill_no_key to Tone.Caution
        row.isDefault -> R.string.settings_models_pill_default to Tone.Brand
        else -> return null
    }
    return { StatusPill(stringResource(text), tone) }
}

private val PagesUnderModels = SettingsPage.entries.filter { it.parent == SettingsPage.Models }

private fun ProviderRow.editing() = Editing.Provider(config, isNew = false, hasKey = hasKey, isDefault = isDefault, hasBackupKeys = hasBackupKeys)

/** The form of provider [id], or for an empty one the choice of a new provider. */
private fun openedEditing(state: SettingsUiState, id: String): Editing? =
    if (id.isEmpty()) Editing.PickPreset else state.providers.firstOrNull { it.config.id == id }?.editing()

/** "Helper: automatic · 2 of 3 extras on" */
@Composable
internal fun extrasSummary(state: SettingsUiState): String {
    val helper = state.providers.firstOrNull { it.config.id == state.helperProviderId }?.config
    val helperText = helper?.let { stringResource(R.string.settings_hub_extras_helper_named, providerName(it.name)) }
        ?: if (state.helperAutomatic) stringResource(R.string.settings_hub_extras_helper_automatic) else stringResource(R.string.settings_hub_extras_helper_chat_model)
    val extras = listOf(state.autoTitle, state.suggestFollowUps, state.reflectAfterTasks)
    return summaryJoin(helperText, pluralStringResource(R.plurals.settings_hub_extras_count, extras.count { it }, extras.count { it }, extras.size))
}

private fun gb(bytes: Long) = "%.1f".format(bytes / 1e9)

/**
 * The "Models in the picker" row's line: every model, "12 of 534 models" once the list is loaded, or how many
 * are chosen before it is.
 */
@Composable
private fun pickerSummary(list: dev.locus.core.data.repository.ModelList?, choice: dev.locus.core.model.PickerChoice?, default: String): String {
    val listed = (list as? dev.locus.core.data.repository.ModelList.Loaded)?.ids
    return when {
        choice == null || choice.all -> stringResource(R.string.settings_models_picker_all)
        listed != null -> {
            val total = listed.distinct().size
            pluralStringResource(R.plurals.settings_models_picker_count, total, dev.locus.core.model.PickerModels.shownCount(choice, listed, default), total)
        }
        else -> {
            val chosen = (choice.chosen + default).filter { it.isNotBlank() }.distinct().size
            pluralStringResource(R.plurals.settings_models_picker_chosen, chosen, chosen)
        }
    }
}

/** The fallback chain, in the order it's tried: move a model up, remove it, or add one. */
@Composable
private fun BackupModels(chain: List<ModelRef>, providers: List<ProviderConfig>, onChange: (List<ModelRef>) -> Unit, onAdd: () -> Unit) {
    JoinedList {
        chain.forEachIndexed { i, ref ->
            val provider = providers.firstOrNull { it.id == ref.providerId } ?: return@forEachIndexed
            piece {
                val model = ref.model.ifBlank { provider.model }
                val name = dev.locus.core.model.ModelNames.display(model)
                ListRow(
                    title = name,
                    subtitle = stringResource(R.string.settings_models_backup_position, i + 1, providerName(provider.name)),
                    leading = { ProviderBadge(provider.name, provider.baseUrl, false, size = IconSize.tile, model = model) },
                    trailing = {
                        // Side by side with no gap: each 48dp button has its own room around the icon, and the
                        // trailing share at 360dp holds two whole buttons only without the row's spacing.
                        androidx.compose.foundation.layout.Row {
                            if (i > 0) {
                                androidx.compose.material3.IconButton(onClick = { onChange(FallbackChain.moveUp(chain, i)) }) {
                                    androidx.compose.material3.Icon(
                                        LocusIcons.Disclosure,
                                        contentDescription = stringResource(R.string.settings_models_backup_earlier, name),
                                        modifier = Modifier.rotate(DISCLOSURE_UP),
                                    )
                                }
                            }
                            androidx.compose.material3.IconButton(onClick = { onChange(chain - ref) }) {
                                androidx.compose.material3.Icon(LocusIcons.Close, contentDescription = stringResource(R.string.settings_models_backup_remove, name))
                            }
                        }
                    },
                )
            }
        }
        if (chain.size < FallbackChain.MAX) {
            piece { AddRow(stringResource(R.string.settings_models_backup_add), onClick = onAdd) }
        }
    }
}

/** Picks a backup model: one of the cloud providers and, optionally, another of its models. */
@Composable
private fun FallbackPicker(
    providers: List<ProviderConfig>,
    onListModels: (ProviderConfig, String?, (Result<List<RemoteModel>>) -> Unit) -> Unit,
    onAdd: (ModelRef) -> Unit,
    onDismiss: () -> Unit,
) {
    // Kept through a rotation, a fold or a window resize, as the open sheet is.
    var id by rememberSaveable { mutableStateOf(providers.firstOrNull()?.id) }
    var model by rememberSaveable { mutableStateOf("") }
    val provider = providers.firstOrNull { it.id == id }
    LocusSheet(
        title = stringResource(R.string.settings_models_backup_add),
        subtitle = stringResource(R.string.settings_models_backup_picker_subtitle),
        onDismiss = onDismiss,
        action = stringResource(R.string.settings_models_backup_picker_action),
        actionEnabled = provider != null && model.ifBlank { provider.model }.isNotBlank(),
        unsavedChanges = model.isNotBlank() || id != providers.firstOrNull()?.id,
        onAction = { provider?.let { onAdd(ModelRef(it.id, model.ifBlank { it.model })) } },
    ) {
        JoinedList {
            providers.forEach { p ->
                piece {
                    val select = { if (id != p.id) { id = p.id; model = "" } }
                    RadioRow(
                        title = providerName(p.name),
                        selected = id == p.id,
                        onSelect = select,
                        subtitle = p.model.takeIf { it.isNotBlank() }?.let { dev.locus.core.model.ModelNames.display(it) } ?: stringResource(R.string.settings_models_not_set),
                        leading = { ProviderBadge(p.name, p.baseUrl, false, size = IconSize.tile, model = p.model) },
                        titleMaxLines = 2,
                        subtitleMaxLines = 2,
                    )
                }
            }
        }
        if (provider != null) {
            ModelField(
                model = model,
                onModel = { m, _ -> model = m },
                canLoad = true,
                load = { callback -> loadPickerModels(provider, onListModels, callback) },
                reloadKey = provider.id,
            )
            SupportingText(
                stringResource(R.string.settings_models_leave_empty, provider.model.ifBlank { stringResource(R.string.settings_models_provider_model) }),
            )
        }
    }
}

@Composable
private fun PresetPicker(onPick: (ProviderPreset) -> Unit, onDismiss: () -> Unit, chatGptPlan: Boolean = true) {
    LocusSheet(title = stringResource(R.string.settings_models_add_provider), subtitle = stringResource(R.string.settings_models_preset_subtitle), onDismiss = onDismiss) {
        JoinedList {
            ProviderPresets.offered(chatGptPlan).forEach { preset ->
                piece {
                    ListRow(
                        title = preset.displayName(LocalResources.current),
                        subtitle = preset.noteText(LocalResources.current),
                        titleMaxLines = 2,
                        subtitleMaxLines = Int.MAX_VALUE,
                        onClick = { onPick(preset) },
                        leading = { ProviderBadge(preset.name, preset.baseUrl, preset.format == ApiFormat.ON_DEVICE, size = IconSize.tile) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ProviderEditor(
    editing: Editing.Provider,
    /** The model's own effort when the provider is offered the move from the old "high"; null otherwise. */
    effortOffer: dev.locus.core.model.Effort?,
    onUseModelEffort: () -> Unit,
    onKeepEffort: () -> Unit,
    chatGptSignedIn: Boolean,
    chatGptEmail: String?,
    chatGpt: ChatGptActions,
    onDeviceModels: List<Pair<OnDeviceModel, ModelState>>,
    ggufModels: List<GgufRow>,
    pausedBytes: Map<String, Long>,
    ramWarnings: Map<String, String?>,
    onModelAction: (String, String) -> Unit,
    onListModels: (ProviderConfig, String?, (Result<List<RemoteModel>>) -> Unit) -> Unit,
    pickerModels: PickerModelsState,
    pickerActions: PickerModelsActions,
    networkDefaults: NetworkDefaults,
    networkSecrets: SavedNetworkSecrets,
    connectionTest: ConnectionTestUi,
    onSave: (ProviderConfig, String?, NetworkSecretEdits, String?, SaveResult) -> Unit,
    onDelete: () -> Unit,
    onMakeDefault: () -> Unit,
    onDismiss: () -> Unit,
    /** It's the only provider: removing it leaves none for chats to switch to. */
    isLast: Boolean = false,
) {
    val initial = editing.config
    var name by rememberSaveable { mutableStateOf(initial.name) }
    var baseUrl by rememberSaveable { mutableStateOf(initial.baseUrl) }
    var model by rememberSaveable { mutableStateOf(initial.model) }
    var key by rememberTypedSecret("provider-key:${initial.id}")
    var backupKeys by rememberTypedSecret("provider-backup-keys:${initial.id}")
    var clearBackupKeys by rememberSaveable { mutableStateOf(false) }
    var effort by rememberSaveable { mutableStateOf(initial.effort) }
    // What's stored: "Use model effort" saves at once, so the cleared field isn't an unsaved change.
    var storedEffort by rememberSaveable { mutableStateOf(initial.effort) }
    var contextWindow by rememberSaveable { mutableStateOf(initial.contextWindow?.toString().orEmpty()) }
    var longestReply by rememberSaveable { mutableStateOf(initial.longestReply?.toString().orEmpty()) }
    var fast by rememberSaveable { mutableStateOf(initial.fast) }
    val replyProblem = longestReplyProblem(longestReply, contextWindow)
    var confirmDelete by remember { mutableStateOf(false) }
    // Header values and proxy passwords are typed into it, so it's kept as they are: in memory, through a rotation.
    val network = rememberTypedDraft("provider-network:${initial.id}") { NetworkDraft(initial.network) }
    var saveError by remember { mutableStateOf<UiText?>(null) }
    var editingNetwork by remember { mutableStateOf(false) }
    var editingFields by remember { mutableStateOf(false) }
    var browsing by remember { mutableStateOf(false) }
    // An Azure OpenAI resource: its name or endpoint and the deployment instead of an address and a model id.
    val azure = remember(initial.id) { ProviderPresets.editsAsAzure(initial, editing.isNew) }
    var azureEndpoint by rememberSaveable { mutableStateOf(initial.baseUrl) }
    val azureForm = AzureForm(azureEndpoint, model)
    // Claude on Bedrock or Vertex: a region, or a project and location, instead of an address; its own credential fields.
    val cloud = remember(initial.id) { ProviderPresets.editsAsCloud(initial, editing.isNew) }
    var cloudForm by rememberSaveable(stateSaver = CloudFormSaver) { mutableStateOf(cloud?.let { CloudForm.of(it, initial.baseUrl) }) }

    val urlWarning = remember(baseUrl) { insecureUrlWarning(baseUrl) }
    val onDevice = initial.format == ApiFormat.ON_DEVICE
    val signsIn = initial.signsIn
    val hasCredential = if (signsIn) chatGptSignedIn else !initial.requiresKey || editing.hasKey || key.isNotBlank()
    val canSave = name.isNotBlank() && (onDevice || (if (azure) azureForm.baseUrl else baseUrl).isNotBlank()) && model.isNotBlank() && hasCredential && (onDevice || (network.problem == null && replyProblem == null)) &&
        (!azure || azureForm.valid) && cloudForm.let { f -> f == null || (f.valid && f.credentialOk(key)) }
    val localNetwork = rememberLocalNetworkGate()

    // Which of its models the model sheet lists (docs/design/model-picker.md); for a saved provider, beside its model.
    val pickerRow = @Composable {
        if (!editing.isNew) JoinedList {
            piece {
                ListRow(
                    title = stringResource(R.string.settings_models_picker_title),
                    subtitle = pickerSummary(pickerModels.lists[initial.id], pickerModels.choices[initial.id], initial.model),
                    subtitleMaxLines = 2,
                    onClick = { pickerActions.prepare(); browsing = true },
                    leading = { IconTile(LocusIcons.Library) },
                    trailing = { dev.locus.core.designsystem.RowChevron() },
                )
            }
        }
    }

    // Something typed that Save hasn't stored: a stray tap outside asks first (#554).
    val unsaved = name != initial.name || baseUrl != initial.baseUrl || model != initial.model || effort != storedEffort ||
        key.isNotBlank() || backupKeys.isNotBlank() || clearBackupKeys || contextWindow != initial.contextWindow?.toString().orEmpty() ||
        longestReply != initial.longestReply?.toString().orEmpty() || fast != initial.fast ||
        network.dirty
    LocusSheet(
        title = if (editing.isNew) stringResource(R.string.settings_models_new_provider) else initial.name,
        onDismiss = onDismiss,
        unsavedChanges = unsaved,
        action = stringResource(R.string.settings_models_save),
        actionEnabled = canSave,
        problem = saveError?.asString(),
        onAction = {
            val config = initial.copy(
                // Azure: the v1 address the fields show ("Requests go to …"), never an older form still in baseUrl.
                name = name.trim(), baseUrl = if (azure) azureForm.baseUrl else baseUrl.trimEnd('/'), model = model, effort = effort,
                // On the phone the window is the model's own: an imported GGUF model's context, LiteRT-LM's fixed one otherwise.
                contextWindow = if (onDevice) {
                    ggufModels.firstOrNull { it.model.id == model }?.model?.contextTokens
                } else {
                    contextWindow.filter(Char::isDigit).toIntOrNull()?.takeIf { it > 0 }
                },
                network = if (onDevice) initial.network else network.network(),
                longestReply = longestReply.toIntOrNull(),
                fast = fast,
            )
            val newKey = key.takeIf { it.isNotBlank() }
            // Null keeps the saved backup keys; empty removes them.
            val newBackups = backupKeys.takeIf { it.isNotBlank() } ?: "".takeIf { clearBackupKeys }
            saveError = null
            val done: SaveResult = { saveError = it }
            if (onDevice) {
                onSave(config, newKey, NetworkSecretEdits(), null, done)
            } else {
                val secrets = network.secrets()
                localNetwork.run(config.baseUrl) { onSave(config, newKey, secrets, newBackups, done) }
            }
        },
    ) {
        ProseField(name, { name = it }, label = stringResource(R.string.settings_models_name), singleLine = true, keyboardOptions = KeyboardOptions(imeAction = if (onDevice) ImeAction.Done else ImeAction.Next))
        if (onDevice) {
            OnDeviceModelPicker(onDeviceModels, pausedBytes, ramWarnings, selected = model, onSelect = { model = it }, onAction = onModelAction)
            GgufModelChoices(ggufModels, selected = model, onSelect = { model = it })
            pickerRow()
        } else {
            if (signsIn) ChatGptAccountSection(initial.id, chatGptSignedIn, chatGptEmail, chatGpt)
            val unconfirmed = unconfirmedNote(initial)
            if (azure) {
                AzureFields(azureForm, onChange = { f -> azureEndpoint = f.endpoint; model = f.deployment; baseUrl = f.baseUrl })
            }
            cloudForm?.let { f -> CloudFields(f, onChange = { cloudForm = it; baseUrl = it.baseUrl }) }
            // Under a form of its own; the plain address field below says it itself.
            if (signsIn || azure || cloud != null) unconfirmed?.let { Text(it.asString(), style = LocusType.supporting, color = Locus.colors.onCautionContainer) }
            // A ChatGPT provider's address is fixed: its tokens are only for api.openai.com.
            if (!signsIn && !azure && cloud == null) OutlinedTextField(
                baseUrl,
                { baseUrl = it.trim() },
                label = { Text(stringResource(R.string.settings_models_base_url)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                supportingText = listOfNotNull(unconfirmed, urlWarning).takeIf { it.isNotEmpty() }?.let { notes ->
                    { Column { notes.forEach { Text(it.asString(), color = Locus.colors.onCautionContainer) } } }
                },
            )
            if (!signsIn && !azure && cloud == null) {
                CleartextNote(baseUrl)
                LocalNetworkNote(baseUrl, localNetwork)
            }
            if (initial.requiresKey) {
                if (cloud != null) {
                    CloudCredentialFields(
                        cloud, key, { key = it }, saved = editing.hasKey, scope = initial.id,
                        onServiceAccountProject = { p ->
                            cloudForm?.takeIf { it.project.isBlank() }?.copy(project = p)?.let { f -> cloudForm = f; baseUrl = f.baseUrl }
                        },
                    )
                } else {
                    PasswordField(
                        key,
                        { key = it },
                        label = stringResource(if (editing.hasKey) R.string.settings_models_api_key_saved else R.string.settings_models_api_key),
                    )
                }
                val backupsSaved = editing.hasBackupKeys && !clearBackupKeys
                // Backup keys rotate plain API keys; a cloud credential (signed or minted) has one.
                if (cloud == null) PasswordField(
                    backupKeys,
                    { backupKeys = it },
                    label = stringResource(if (backupsSaved) R.string.settings_models_backup_keys_saved else R.string.settings_models_backup_keys),
                    supportingText = stringResource(R.string.settings_models_backup_keys_hint),
                )
                // Under the field rather than in it: the field's end holds show/hide.
                if (backupsSaved && backupKeys.isEmpty()) {
                    TextButton(onClick = { clearBackupKeys = true }) { Text(stringResource(R.string.settings_models_backup_keys_remove)) }
                }
            }
            // Azure's model is the deployment, typed above: its model list names models, not deployments.
            // Read here, not when the list is asked for: what's loaded is the address [loadsModelsByItself] looked at.
            val address = baseUrl
            if (!azure) ModelField(
                model = model,
                onModel = { id, window -> contextWindow = windowAfterModel(contextWindow, model, id, window); model = id },
                canLoad = baseUrl.isNotBlank() && hasCredential,
                load = { callback -> onListModels(initial.copy(baseUrl = address.trimEnd('/')), key, callback) },
                reloadKey = address + key.length + chatGptSignedIn,
                auto = loadsModelsByItself(initial, address),
                // Nothing is asked of an address changed outside Locus until a save confirms it; its field says so.
                loadNote = when {
                    initial.addressUnconfirmed -> null
                    initial.requiresKey -> R.string.settings_models_load_note
                    else -> R.string.settings_models_load_note_no_key
                },
                beforeLoad = { localNetwork.run(address, it) },
            )
            OutlinedTextField(
                contextWindow,
                { contextWindow = it.asciiDigits(8) },
                label = { Text(stringResource(R.string.settings_models_context_window)) },
                placeholder = { Text(stringResource(R.string.settings_models_context_window_placeholder)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = if (signsIn) ImeAction.Done else ImeAction.Next),
                supportingText = { Text(stringResource(R.string.settings_models_context_window_hint)) },
                modifier = Modifier.fillMaxWidth(),
            )
            // The ChatGPT plan takes no output limit.
            if (!signsIn) LongestReplyField(longestReply, { longestReply = it }, replyProblem, initial.format)
            if (FastMode.offered(initial.format, baseUrl)) FastModeRow(fast, { fast = it }, FastMode.factor(initial.format, baseUrl, model), model)
            pickerRow()
            ProviderNetworkRow(network, networkDefaults, onOpen = { editingNetwork = true })
            if (dev.locus.core.model.RequestFieldRules.supports(initial.format)) ProviderFieldsRow(network, onOpen = { editingFields = true })
            if (TestBlock.offered(initial)) ConnectionTestSection(
                config = initial,
                state = connectionTest.state,
                block = TestBlock.of(initial, editing.isNew, unsaved, hasCredential = if (signsIn) chatGptSignedIn else !initial.requiresKey || editing.hasKey, offline = connectionTest.offline),
                onRun = connectionTest.onRun,
            )
        }
        if (dev.locus.core.model.Effort.supports(initial.format, baseUrl)) {
            // Only while the control still shows the stored "high": a level picked here is the user's own.
            if (effortOffer != null && effort == dev.locus.core.model.EffortDefaults.LEGACY_DEFAULT) {
                EffortOfferBanner(
                    title = stringResource(R.string.settings_models_effort_offer_title),
                    modelEffort = effortOffer,
                    onUse = {
                        effort = ""
                        storedEffort = ""
                        onUseModelEffort()
                    },
                    onKeep = onKeepEffort,
                )
            }
            Text(stringResource(R.string.settings_models_effort), style = LocusType.label)
            // Blank is "Default": no level is sent and the model uses its own.
            val levels = listOf("", "low", "medium", "high", "xhigh")
            ChoiceChips(
                listOf(
                    stringResource(R.string.settings_models_effort_default),
                    stringResource(R.string.settings_models_effort_low),
                    stringResource(R.string.settings_models_effort_medium),
                    stringResource(R.string.settings_models_effort_high),
                    stringResource(R.string.settings_models_effort_xhigh),
                ),
                selected = levels.indexOf(effort), onSelect = { effort = levels[it] },
            )
            val modelDefault = dev.locus.core.model.Effort.modelDefault(initial.format, baseUrl, model)
            SupportingText(
                if (modelDefault != null) {
                    stringResource(R.string.settings_models_effort_note_model, stringResource(modelDefault.labelRes).lowercase())
                } else {
                    stringResource(R.string.settings_models_effort_note)
                },
            )
        }
        if (!editing.isNew) {
            if (!editing.isDefault) TextButton(onClick = onMakeDefault) { Text(stringResource(R.string.settings_models_make_default)) }
            // The one thing here that removes something: last, and labelled in red.
            MainButton(stringResource(R.string.settings_models_remove_provider), onClick = { confirmDelete = true }, Modifier.fillMaxWidth(), tonal = true, tone = Tone.Critical)
        }
    }

    SheetWhen(editingNetwork) {
        ProviderNetworkSheet(
            providerId = initial.id,
            providerName = name.ifBlank { initial.name },
            signsIn = signsIn,
            draft = network,
            defaults = networkDefaults,
            savedSecrets = networkSecrets,
            onDismiss = { editingNetwork = false },
        )
    }

    SheetWhen(editingFields) {
        ProviderFieldsSheet(
            providerId = initial.id,
            providerName = name.ifBlank { initial.name },
            format = initial.format,
            draft = network,
            savedSecrets = networkSecrets,
            onDismiss = { editingFields = false },
        )
    }

    SheetWhen(browsing) {
        dev.locus.core.ui.ModelBrowserSheet(
            provider = dev.locus.core.ui.BrowserProvider(initial.id, initial.name, initial.baseUrl, initial.format, initial.model, initial.contextWindow),
            list = pickerModels.lists[initial.id],
            choice = pickerModels.choices[initial.id] ?: dev.locus.core.model.PickerChoice.ALL,
            catalog = pickerModels.catalog,
            onChange = { pickerActions.change(initial.id, it) },
            onRetry = { pickerActions.retry(initial.id) },
            onDismiss = { browsing = false },
        )
    }

    SheetWhen(confirmDelete) {
        ConfirmSheet(
            title = stringResource(R.string.settings_models_remove_title, initial.name),
            message = stringResource(removeProviderMessage(signsIn, hasKey = editing.hasKey, last = isLast)),
            confirmLabel = stringResource(R.string.settings_models_remove_confirm),
            tone = Tone.Critical,
            onConfirm = onDelete,
            onDismiss = { confirmDelete = false },
        )
    }
}

/** Why [reply], the typed Longest reply, can't be saved next to [window], the typed context window; null when it can (empty: the default). */
internal fun longestReplyProblem(reply: String, window: String): UiText? {
    val tokens = reply.toIntOrNull()
    val fits = window.toIntOrNull()?.takeIf { it > 0 }
    return when {
        reply.isEmpty() -> null
        tokens == null || tokens < ProviderConfig.MIN_LONGEST_REPLY -> UiText.Res(R.string.settings_models_longest_reply_small, ProviderConfig.MIN_LONGEST_REPLY)
        fits != null && tokens >= fits -> UiText.Res(R.string.settings_models_longest_reply_large)
        else -> null
    }
}

/** Fast mode on a provider that sells it ([FastMode], #901): what it costs on [model] is [factor] times as much; null where that has none. */
@Composable
private fun FastModeRow(checked: Boolean, onChange: (Boolean) -> Unit, factor: Double?, model: String) {
    val locale = LocalConfiguration.current.locales[0]
    JoinedList {
        piece {
            SwitchRow(
                title = stringResource(R.string.settings_models_fast),
                checked = checked,
                onCheckedChange = onChange,
                subtitle = when {
                    model.isBlank() -> stringResource(R.string.settings_models_fast_hint)
                    factor == null -> stringResource(R.string.settings_models_fast_none, model)
                    else -> stringResource(R.string.settings_models_fast_cost, model, NumberFormat.getNumberInstance(locale).format(factor))
                },
            )
        }
    }
}

/** The most tokens one reply may use (#901); empty for Locus's own limit, which Chat Completions doesn't send. */
@Composable
private fun LongestReplyField(value: String, onValue: (String) -> Unit, problem: UiText?, format: ApiFormat) {
    OutlinedTextField(
        value,
        { onValue(it.asciiDigits(8)) },
        label = { Text(stringResource(R.string.settings_models_longest_reply)) },
        placeholder = {
            Text(
                if (format == ApiFormat.OPENAI_CHAT) stringResource(R.string.settings_models_longest_reply_none)
                else stringResource(R.string.settings_models_longest_reply_default, ProviderConfig.DEFAULT_OUTPUT_TOKENS),
            )
        },
        singleLine = true,
        isError = problem != null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        supportingText = { Text(problem?.asString() ?: stringResource(R.string.settings_models_longest_reply_hint)) },
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * The offer to move a provider saved with the old "high" default to the model's own effort
 * (docs/design/cost.md#effort): why, what it costs and what happens to existing chats, then one tap either
 * way. Never applied without the tap; Keep High stores the answer so the offer doesn't come back. A second
 * tap before the settings update changes nothing more (both answers are idempotent).
 */
@Composable
private fun EffortOfferBanner(
    title: String,
    modelEffort: dev.locus.core.model.Effort,
    onUse: () -> Unit,
    onKeep: () -> Unit,
    modifier: Modifier = Modifier,
) {
    dev.locus.core.designsystem.Banner(
        text = stringResource(R.string.settings_models_effort_offer_text, stringResource(modelEffort.labelRes).lowercase()),
        tone = Tone.Neutral,
        modifier = modifier,
        title = title,
        actionsBelow = true,
    ) {
        TextButton(onClick = onKeep) { Text(stringResource(R.string.settings_models_effort_offer_keep)) }
        TextButton(onClick = onUse) { Text(stringResource(R.string.settings_models_effort_offer_use)) }
    }
}

/**
 * Model picker: fetches the provider's models once the address and key are filled in ([auto]), or when the user
 * taps Load models, and offers them as a searchable list. Typing an id by hand still works for providers that don't list.
 */
@Composable
internal fun ModelField(
    model: String,
    onModel: (String, Int?) -> Unit,
    canLoad: Boolean,
    load: ((Result<List<RemoteModel>>) -> Unit) -> Unit,
    reloadKey: Any,
    /** False while the address is one being typed ([loadsModelsByItself]): then only a tap loads the list. */
    auto: Boolean = true,
    /** What a tap on Load models sends, under the button; null offers no button. */
    loadNote: Int? = null,
    /** Runs a tapped load, after asking for what it needs (local network access). */
    beforeLoad: (() -> Unit) -> Unit = { it() },
) {
    var models by remember { mutableStateOf<List<RemoteModel>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<UiText?>(null) }
    var open by remember { mutableStateOf(false) }
    // Each fetch gets a number; a slower, older answer (e.g. for a half-typed key) is ignored, so its
    // error can't sit under a list that a later fetch loaded.
    var generation by remember { mutableIntStateOf(0) }
    val fetch = {
        val mine = ++generation
        loading = true
        error = null
        load { result ->
            if (mine != generation) return@load
            loading = false
            result.onSuccess { models = it; error = null }.onFailure { error = loadFailure(it) }
        }
    }
    LaunchedEffect(reloadKey, canLoad, auto) {
        if (!auto) {
            // Another address or key than the list (or an answer still to come) was for.
            generation++
            models = emptyList()
            loading = false
            error = null
        } else if (canLoad) {
            kotlinx.coroutines.delay(600) // wait until typing pauses
            fetch()
        }
    }
    val matches = models.filter { model.isBlank() || it.id.contains(model, true) || it.displayName.contains(model, true) }.take(40)
    Column {
        OutlinedTextField(
            model,
            { onModel(it.trim(), null); open = true },
            label = { Text(stringResource(R.string.settings_models_model)) },
            placeholder = { Text(stringResource(if (loading) R.string.settings_models_loading else R.string.settings_models_pick)) },
            singleLine = true,
            // Done: what follows is a list to pick from, or a button to load it.
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth(),
            trailingIcon = {
                if (models.isNotEmpty()) TextButton(onClick = { open = !open }) { Text(if (open) stringResource(R.string.settings_models_hide) else pluralStringResource(R.plurals.settings_models_count, models.size, models.size)) }
            },
            supportingText = error?.let { { Text(it.asString(), color = Locus.colors.critical) } },
        )
        if (!auto) {
            LoadModelsButton(loading, loadNote, enabled = canLoad && !loading, onClick = { beforeLoad(fetch) })
        }
        if (open && matches.isNotEmpty()) ModelMatches(matches, onPick = { onModel(it.id, it.contextWindow); open = false })
    }
}

/** Loads the list for an address the user has finished; the note says what the tap sends. */
@Composable
private fun LoadModelsButton(loading: Boolean, note: Int?, enabled: Boolean, onClick: () -> Unit) {
    if (note == null) return
    MainButton(stringResource(if (loading) R.string.settings_models_loading else R.string.settings_models_load), onClick, Modifier.fillMaxWidth(), enabled = enabled, busy = loading, tonal = true)
    SupportingText(stringResource(note))
}

private fun loadFailure(e: Throwable): UiText =
    e.message?.takeIf { it.isNotBlank() }?.let { UiText.Res(R.string.settings_models_load_failed, it.take(120)) } ?: UiText.Res(R.string.settings_models_load_failed_unknown)

/** The models that match what's typed in [ModelField]; a tap picks one. */
@Composable
private fun ModelMatches(matches: List<RemoteModel>, onPick: (RemoteModel) -> Unit) {
    JoinedList {
        piece {
            Column(Modifier.heightIn(max = Sizes.inlineScroll).verticalScroll(rememberScrollState())) {
                matches.forEach { m ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onPick(m) }.padding(horizontal = Spacing.md, vertical = Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ModelLogo(m.id, size = IconSize.large)
                        Column(Modifier.weight(1f).padding(start = Spacing.sm)) {
                            Text(m.displayName, style = LocusType.rowSupporting)
                            if (m.displayName != m.id) SupportingText(m.id, style = LocusType.mono)
                        }
                        m.contextWindow?.let { SupportingText(compactCount(it.toLong()), style = LocusType.mono) }
                    }
                }
            }
        }
    }
}

@Composable
private fun OnDeviceModelPicker(
    models: List<Pair<OnDeviceModel, ModelState>>,
    pausedBytes: Map<String, Long>,
    ramWarnings: Map<String, String?>,
    selected: String,
    onSelect: (String) -> Unit,
    onAction: (String, String) -> Unit,
) {
    SupportingText(
        stringResource(R.string.settings_models_on_device_note),
    )
    models.forEach { (m, state) ->
        Column(Modifier.fillMaxWidth().radioChoice(selected == m.id) { onSelect(m.id) }.padding(vertical = Spacing.xs)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RowRadio(selected == m.id)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_models_on_device_size, m.name, gb(m.sizeBytes)), style = LocusType.rowSupporting)
                    SupportingText(m.descriptionText())
                    ramWarnings[m.id]?.let { Text(it, style = LocusType.supporting, color = Locus.colors.caution) }
                }
            }
            OnDeviceModelStatus(m, state, onAction, indent = true, ramWarning = ramWarnings[m.id], paused = pausedBytes[m.id])
        }
    }
}

/** Imported GGUF models as choices for the on-device provider's default model. */
@Composable
internal fun GgufModelChoices(rows: List<GgufRow>, selected: String, onSelect: (String) -> Unit) {
    if (rows.isEmpty()) {
        SupportingText(stringResource(R.string.settings_models_gguf_empty))
        return
    }
    rows.forEach { row ->
        val m = row.model
        Row(Modifier.fillMaxWidth().radioChoice(selected == m.id) { onSelect(m.id) }.padding(vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            RowRadio(selected == m.id)
            Column(Modifier.weight(1f)) {
                Text(summaryJoin(listOfNotNull(m.name, m.quant, stringResource(R.string.settings_models_gb, gb(m.sizeBytes)))), style = LocusType.rowSupporting)
                SupportingText(stringResource(if (m.tools) R.string.settings_models_gguf_tools else R.string.settings_models_gguf_chat_only))
                row.ramWarning?.let { Text(it, style = LocusType.supporting, color = Locus.colors.caution) }
                // Over Play's background memory limit (#658): a note under the RAM warning; not for a model refused as too large.
                row.background?.takeIf { !row.tooLarge }?.let { Text(it.text(LocalResources.current), style = LocusType.supporting, color = Locus.colors.onCautionContainer) }
            }
        }
    }
}

/** The warning to show before downloading or loading [m] on this phone, if any, in the app's language. */
private fun SettingsUiState.ramWarning(res: Resources, m: OnDeviceModel): String? =
    ramChecks[m.id]?.let(MemoryGate::warningOf)?.text(res, m.name)

/**
 * Download progress and the action that fits the model's state (download, pause, resume, delete, retry).
 * [paused] is how much of a stopped download is already on the phone; Resume carries on from there.
 */
@Composable
private fun OnDeviceModelStatus(
    m: OnDeviceModel,
    state: ModelState,
    onAction: (String, String) -> Unit,
    indent: Boolean,
    ramWarning: String? = null,
    paused: Long? = null,
) {
    val pad = Modifier.padding(start = if (indent) Spacing.xxl else 0.dp)
    // Below the model's memory minimum: warn and ask before a multi-gigabyte download, but allow it.
    var confirmDownload by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    SheetWhen(confirmDownload) {
        ConfirmSheet(
            title = stringResource(R.string.settings_models_download_anyway_title, m.name),
            message = ramWarning,
            confirmLabel = stringResource(R.string.settings_models_download_anyway),
            onConfirm = { confirmDownload = false; onAction(m.id, "download") },
            onDismiss = { confirmDownload = false },
        )
    }
    val download = { if (ramWarning != null) confirmDownload = true else onAction(m.id, "download") }
    when (state) {
        ModelState.NotDownloaded -> if (paused != null) {
            DownloadProgress(paused, m.sizeBytes, pad, stringResource(R.string.settings_models_resume), download)
        } else {
            TextButton(onClick = download, modifier = pad) { Text(stringResource(R.string.settings_models_download)) }
        }
        is ModelState.Downloading -> Column {
            DownloadProgress(state.bytes, state.total, pad, stringResource(R.string.settings_models_pause)) { onAction(m.id, "cancel") }
            if (state.wifiOnly) WifiOnlyRow(pad) { onAction(m.id, "anynetwork") }
        }
        ModelState.Verifying -> SupportingText(stringResource(R.string.settings_models_verifying), pad)
        ModelState.Ready -> Row(pad, verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.settings_models_downloaded), Modifier.weight(1f), style = LocusType.supporting, color = MaterialTheme.colorScheme.primary)
            TextButton(onClick = { confirmDelete = true }) { Text(stringResource(R.string.settings_models_delete)) }
        }
        is ModelState.Failed -> Column(pad) {
            Text(state.message, style = LocusType.supporting, color = Locus.colors.critical)
            TextButton(onClick = download) { Text(stringResource(R.string.settings_models_retry)) }
        }
    }
    SheetWhen(confirmDelete) {
        ConfirmSheet(
            title = stringResource(R.string.settings_models_delete_title, m.name),
            message = stringResource(R.string.settings_models_delete_message, gb(m.sizeBytes)),
            confirmLabel = stringResource(R.string.settings_models_delete),
            tone = Tone.Critical,
            onConfirm = { confirmDelete = false; onAction(m.id, "delete") },
            onDismiss = { confirmDelete = false },
        )
    }
}

/** A download set to wait for Wi-Fi (Settings → Battery & heat), with the way to go ahead on mobile data. */
@Composable
internal fun WifiOnlyRow(modifier: Modifier, onUseMobileData: () -> Unit) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        SupportingText(stringResource(R.string.settings_models_wifi_only), Modifier.weight(1f))
        TextButton(onClick = onUseMobileData) { Text(stringResource(R.string.settings_models_use_mobile_data)) }
    }
}

/** A download's progress bar with its size so far, and one action (Pause or Resume). */
@Composable
private fun DownloadProgress(bytes: Long, total: Long, modifier: Modifier, action: String, onClick: () -> Unit) {
    Column(modifier) {
        Meter(meterFraction(bytes, total), tone = Tone.Live, contentDescription = stringResource(R.string.settings_models_download_progress))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.settings_models_progress, bytes / 1_000_000, total / 1_000_000), Modifier.weight(1f), style = LocusType.mono)
            TextButton(onClick = onClick) { Text(action) }
        }
    }
}

/** What's wrong with [url] as an address; null when it can be used. Plain http to a public one has its own note ([CleartextNote]). */
internal fun insecureUrlWarning(url: String): UiText? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return if (url.isBlank()) null else UiText.Res(R.string.settings_models_invalid_url)
    if (uri.scheme == "https") return null
    if (uri.scheme != "http") return UiText.Res(R.string.settings_models_use_http)
    return if (uri.host == null) UiText.Res(R.string.settings_models_invalid_url) else null
}

/** [LocusIcons.Disclosure] turned to point up ("earlier"); it never mirrors, so up stays up right to left. */
private const val DISCLOSURE_UP = 270f
