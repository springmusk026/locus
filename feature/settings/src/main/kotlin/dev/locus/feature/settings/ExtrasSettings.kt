package dev.locus.feature.settings

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.labelRes
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.HelperPrompt
import dev.locus.core.model.ProviderConfig
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.ui.providerName
import dev.locus.core.designsystem.RadioRow

/** The helper model and the small chat extras: titles, follow-ups, lessons after tasks, and their prompts. */
@Composable
internal fun ExtrasSettings(
    state: SettingsUiState,
    onBack: () -> Unit,
    onSetHelper: (String?, String, Boolean) -> Unit,
    onSetAutoTitle: (Boolean) -> Unit,
    onSetSuggest: (Boolean) -> Unit,
    onSetReflect: (Boolean) -> Unit,
    onSetPrompt: (HelperPrompt, String?) -> Unit,
    onListModels: (ProviderConfig, String?, (Result<List<RemoteModel>>) -> Unit) -> Unit,
    /** The helper model's retirement warning's Switch: the only path that changes it. */
    onSwitchRetiring: (RetiringModel) -> Unit = {},
) {
    // The open sheet, and what's picked or typed in it, are kept through a rotation, a fold or a window resize.
    var editingHelper by rememberSaveable { mutableStateOf(false) }
    var editingPrompt by rememberSaveable { mutableStateOf<HelperPrompt?>(null) }
    val helper = state.providers.firstOrNull { it.config.id == state.helperProviderId }?.config

    SettingsPageScaffold(stringResource(R.string.settings_extras_title), onBack) {
        item {
            JoinedList {
                piece {
                    ListRow(
                        title = stringResource(R.string.settings_extras_helper_title),
                        modifier = Modifier.setting(Setting.HelperModel),
                        subtitle = helper?.let { summaryJoin(providerName(it.name), dev.locus.core.model.ModelNames.display(state.helperModel.ifBlank { it.model })) }
                            ?: if (state.helperAutomatic) stringResource(R.string.settings_extras_helper_automatic_row) else stringResource(R.string.settings_extras_helper_same),
                        subtitleMaxLines = 2,
                        onClick = { editingHelper = true },
                        leading = {
                            when {
                                helper != null -> ProviderBadge(helper.name, helper.baseUrl, false, size = IconSize.tile)
                                state.helperAutomatic -> IconTile(LocusIcons.Sparkle)
                                else -> IconTile(LocusIcons.Chats)
                            }
                        },
                        trailing = { RowChevron() },
                    )
                }
            }
        }
        state.retirements.helper?.let { notice -> item { HelperModelRetirement(notice, state.reviewerMode, onSwitch = onSwitchRetiring) } }
        item {
            SectionNote(
                stringResource(R.string.settings_extras_helper_note),
                NotePadding,
            )
        }
        item { SectionLabel(stringResource(R.string.settings_extras_chat_section), large = true) }
        item {
            JoinedList {
                piece {
                    SwitchRow(
                        title = stringResource(R.string.settings_extras_auto_title_title),
                        modifier = Modifier.setting(Setting.ChatNames),
                        checked = state.autoTitle,
                        onCheckedChange = onSetAutoTitle,
                        subtitle = stringResource(R.string.settings_extras_auto_title_subtitle),
                        icon = LocusIcons.Chats,
                    )
                }
                piece {
                    SwitchRow(
                        title = stringResource(R.string.settings_extras_suggest_title),
                        modifier = Modifier.setting(Setting.FollowUps),
                        checked = state.suggestFollowUps,
                        onCheckedChange = onSetSuggest,
                        subtitle = stringResource(R.string.settings_extras_suggest_subtitle),
                        icon = LocusIcons.Send,
                    )
                }
                piece {
                    SwitchRow(
                        title = stringResource(R.string.settings_extras_reflect_title),
                        modifier = Modifier.setting(Setting.LearnAfterTasks),
                        checked = state.reflectAfterTasks,
                        onCheckedChange = onSetReflect,
                        subtitle = stringResource(R.string.settings_extras_reflect_subtitle),
                        icon = LocusIcons.Note,
                    )
                }
            }
        }
        item { SectionLabel(stringResource(R.string.settings_extras_prompts_section), Modifier.setting(Setting.Prompts), large = true) }
        item {
            JoinedList {
                HelperPrompt.entries.forEach { prompt ->
                    piece {
                        ListRow(
                            title = stringResource(prompt.labelRes),
                            modifier = Modifier.settingAnchor(Setting.prompt(prompt)),
                            subtitle = stringResource(if (prompt in state.helperPrompts) R.string.settings_extras_prompt_edited else R.string.settings_extras_prompt_default),
                            onClick = { editingPrompt = prompt },
                            leading = { IconTile(prompt.icon) },
                            trailing = { RowChevron() },
                        )
                    }
                }
            }
        }
        item {
            SectionNote(
                stringResource(R.string.settings_extras_prompts_note),
                NotePadding,
            )
        }
    }

    SheetFor(editingPrompt?.let { it to state.helperPrompts[it] }) { (prompt, saved) ->
        HelperPromptSheet(
            prompt = prompt,
            saved = saved,
            onSave = { text -> onSetPrompt(prompt, text); editingPrompt = null },
            onDismiss = { editingPrompt = null },
        )
    }

    SheetWhen(editingHelper) {
        HelperSheet(
            providers = state.providers.map { it.config }.filter { it.format != ApiFormat.ON_DEVICE },
            selectedId = state.helperProviderId,
            selectedModel = state.helperModel,
            selectedAutomatic = state.helperAutomatic,
            onListModels = onListModels,
            onSave = { id, model, automatic -> onSetHelper(id, model, automatic); editingHelper = false },
            onDismiss = { editingHelper = false },
        )
    }
}

/** Picks the helper model: Automatic, the same as each chat, or a provider and, optionally, a cheaper model on it. */
@Composable
private fun HelperSheet(
    providers: List<ProviderConfig>,
    selectedId: String?,
    selectedModel: String,
    selectedAutomatic: Boolean,
    onListModels: (ProviderConfig, String?, (Result<List<RemoteModel>>) -> Unit) -> Unit,
    onSave: (String?, String, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var id by rememberSaveable { mutableStateOf(selectedId) }
    var model by rememberSaveable { mutableStateOf(selectedModel) }
    // Only read while no provider is chosen.
    var automatic by rememberSaveable { mutableStateOf(selectedAutomatic) }
    LocusSheet(
        title = stringResource(R.string.settings_extras_sheet_title),
        subtitle = stringResource(R.string.settings_extras_sheet_subtitle),
        onDismiss = onDismiss,
        action = stringResource(R.string.settings_extras_sheet_save),
        unsavedChanges = id != selectedId || model != selectedModel || (id == null && automatic != selectedAutomatic),
        onAction = { onSave(id, if (id == null) "" else model, id == null && automatic) },
    ) {
        JoinedList {
            piece {
                HelperOption(
                stringResource(R.string.settings_extras_option_automatic_title),
                stringResource(R.string.settings_extras_option_automatic_subtitle),
                selected = id == null && automatic,
                onClick = { id = null; model = ""; automatic = true },
            ) { IconTile(LocusIcons.Sparkle) }
            }
            piece {
                HelperOption(stringResource(R.string.settings_extras_helper_same), stringResource(R.string.settings_extras_option_same_subtitle), selected = id == null && !automatic, onClick = { id = null; model = ""; automatic = false }) {
                    IconTile(LocusIcons.Chats)
                }
            }
            providers.forEach { p ->
                piece {
                    HelperOption(providerName(p.name), dev.locus.core.model.ModelNames.display(p.model), selected = id == p.id, onClick = { if (id != p.id) { id = p.id; model = "" } }) {
                        ProviderBadge(p.name, p.baseUrl, false, size = IconSize.tile)
                    }
                }
            }
        }
        val provider = providers.firstOrNull { it.id == id }
        if (provider != null) {
            ModelField(
                model = model,
                onModel = { m, _ -> model = m },
                canLoad = true,
                load = { callback -> loadPickerModels(provider, onListModels, callback) },
                reloadKey = provider.id,
            )
            SupportingText(
                stringResource(R.string.settings_extras_model_hint, provider.model),
            )
        }
    }
}

@Composable
private fun HelperOption(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit, leading: @Composable () -> Unit) {
    RadioRow(
        title = title,
        selected = selected,
        onSelect = onClick,
        subtitle = subtitle,
        titleMaxLines = 2,
        subtitleMaxLines = 6,
        leading = leading,
    )
}
