package dev.locus.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import dev.locus.core.designsystem.ChoiceRow
import dev.locus.core.designsystem.ProseField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.TextArea
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.helperTimeLimitLabel
import dev.locus.core.data.integrations.disclosureLines
import dev.locus.core.model.AiDisclosure
import dev.locus.core.model.HelperTimeLimit
import dev.locus.core.model.ScheduledStepLimit
import dev.locus.core.data.tasks.ScheduledRun
import androidx.compose.ui.platform.LocalConfiguration
import dev.locus.core.model.MemoryApproval
import dev.locus.core.designsystem.Spacing

/** Who the agent is and how it should work with you. */
@Composable
internal fun AgentSettings(
    state: SettingsUiState,
    onBack: () -> Unit,
    onSaveInstructions: (String) -> Unit,
    onOpenAgentSetup: () -> Unit,
    onSetTaskBudget: (dev.locus.core.model.TaskBudget) -> Unit = {},
    onSetHelperReports: (Boolean) -> Unit = {},
    onSetHelperTimeout: (Int) -> Unit = {},
    onSetColdClearing: (Boolean) -> Unit = {},
    onSetMemoryApproval: (MemoryApproval) -> Unit = {},
    onSetAiDisclosure: (AiDisclosure) -> Unit = {},
    onSetScheduledSteps: (Int) -> Unit = {},
) {
    // Everything else here saves as it changes; the instructions wait for Save, so leaving with them unsaved asks (#554).
    var instructions by rememberSaveable(state.customInstructions) { mutableStateOf(state.customInstructions) }
    val back = dev.locus.core.designsystem.rememberUnsavedChangesGuard(instructions != state.customInstructions, onBack)
    SettingsPageScaffold(stringResource(R.string.settings_agent_title), back) {
        item { SectionLabel(stringResource(R.string.settings_agent_identity_section), large = true) }
        item {
            JoinedList {
                piece {
                    ListRow(
                        title = stringResource(R.string.settings_agent_identity_title),
                        modifier = Modifier.setting(Setting.Identity),
                        subtitle = stringResource(R.string.settings_agent_identity_subtitle),
                        subtitleMaxLines = 2,
                        onClick = onOpenAgentSetup,
                        leading = { IconTile(LocusIcons.Edit) },
                        trailing = { RowChevron() },
                    )
                }
            }
        }
        item { SectionLabel(stringResource(R.string.settings_agent_instructions_section), Modifier.setting(Setting.Instructions), large = true) }
        item { InstructionsEditor(state.customInstructions, instructions, { instructions = it }, onSaveInstructions) }
        item { SectionNote(stringResource(R.string.settings_agent_instructions_note), NotePadding) }
        item { SectionLabel(stringResource(R.string.settings_agent_budget_section), Modifier.setting(Setting.TaskBudget), large = true) }
        item {
            StateSurface(Tone.Neutral) {
                dev.locus.core.designsystem.TaskBudgetEditor(
                    state.taskBudget,
                    onChange = onSetTaskBudget,
                    costNote = stringResource(R.string.settings_agent_cost_note).takeIf { !state.modelCatalog },
                    costNoteDestination = dev.locus.core.model.SettingsDestination.Models,
                )
            }
        }
        item {
            SectionNote(
                stringResource(R.string.settings_agent_budget_note),
                NotePadding,
            )
        }
        // docs/design/memory-approval.md: only when a memory write asks; the chat's tools and prompt stay the same.
        item { SectionLabel(stringResource(R.string.settings_agent_memory_section), Modifier.setting(Setting.MemoryApproval), large = true) }
        item {
            val choices = MemoryApproval.entries
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                SupportingText(stringResource(R.string.settings_agent_memory_ask_title), Modifier.padding(start = Spacing.sm))
                ChoiceRow(
                    stringResource(R.string.settings_agent_memory_ask_title),
                    choices.map { stringResource(if (it == MemoryApproval.ALWAYS) R.string.settings_agent_memory_ask_always else R.string.settings_agent_memory_ask_outside) },
                    selected = choices.indexOf(state.memoryApproval),
                    onSelect = { onSetMemoryApproval(choices[it]) },
                )
            }
        }
        item {
            SectionNote(
                stringResource(if (state.memoryApproval == MemoryApproval.ALWAYS) R.string.settings_agent_memory_note_always else R.string.settings_agent_memory_note_outside),
                NotePadding,
            )
        }
        // docs/design/ai-marks.md: the line on email and GitHub posts; the approval card shows it too.
        item { SectionLabel(stringResource(R.string.settings_agent_disclosure_section), large = true) }
        item { DisclosureEditor(state.aiDisclosure, state.loading, onSetAiDisclosure) }
        item { SectionNote(disclosureNote(state.aiDisclosure), NotePadding) }
        item { SectionLabel(stringResource(R.string.settings_agent_long_chats_section), large = true) }
        item {
            JoinedList {
                piece {
                    SwitchRow(
                        title = stringResource(R.string.settings_agent_cold_clearing_title),
                        modifier = Modifier.setting(Setting.ClearOldResults),
                        checked = state.clearColdToolResults,
                        onCheckedChange = onSetColdClearing,
                        subtitle = stringResource(R.string.settings_agent_cold_clearing_subtitle),
                        icon = LocusIcons.Clock,
                    )
                }
            }
        }
        item { SectionNote(stringResource(R.string.settings_agent_cold_clearing_note), NotePadding) }
        item { SectionLabel(stringResource(R.string.settings_agent_helpers_section), large = true) }
        item {
            JoinedList {
                piece {
                    SwitchRow(
                        title = stringResource(R.string.settings_agent_helper_reports_title),
                        modifier = Modifier.setting(Setting.HelperReports),
                        checked = state.subagentReportsContinue,
                        onCheckedChange = onSetHelperReports,
                        subtitle = stringResource(R.string.settings_agent_helper_reports_subtitle),
                        icon = LocusIcons.Branch,
                    )
                }
            }
        }
        item { SectionLabel(stringResource(R.string.settings_agent_time_limit_section), Modifier.setting(Setting.HelperTimeLimit), large = true) }
        item {
            val choices = HelperTimeLimit.CHOICES
            ChoiceRow(
                stringResource(R.string.settings_agent_time_limit_section),
                choices.map { helperTimeLimitLabel(LocalResources.current, it) },
                selected = choices.indexOf(HelperTimeLimit.normalized(state.helperTimeoutMinutes)).coerceAtLeast(0),
                onSelect = { onSetHelperTimeout(choices[it]) },
            )
        }
        item {
            SectionNote(
                stringResource(R.string.settings_agent_time_limit_note),
                NotePadding,
            )
        }
        // docs/design/scheduled-runs.md, "Step limit": beside the 8 minutes, which stay fixed.
        item { SectionLabel(stringResource(R.string.settings_agent_task_steps_section), Modifier.setting(Setting.TaskSteps), large = true) }
        item {
            val choices = ScheduledStepLimit.CHOICES
            val locale = LocalConfiguration.current.locales[0]
            ChoiceRow(
                stringResource(R.string.settings_agent_task_steps_section),
                choices.map { String.format(locale, "%d", it) },
                selected = choices.indexOf(ScheduledStepLimit.normalized(state.scheduledMaxSteps)).coerceAtLeast(0),
                onSelect = { onSetScheduledSteps(choices[it]) },
            )
        }
        item {
            val minutes = helperTimeLimitLabel(LocalResources.current, ScheduledRun.RUN_BUDGET.inWholeMinutes.toInt())
            SectionNote(stringResource(R.string.settings_agent_task_steps_note, minutes), NotePadding)
        }
    }
}

/** The switch and, while it's on, the name email gives. Saves as it's typed; the field keeps the text as typed. */
@Composable
private fun DisclosureEditor(disclosure: AiDisclosure, loading: Boolean, onChange: (AiDisclosure) -> Unit) {
    // Taken once the settings are read; until then the switch waits, or it would save an empty name.
    var name by rememberSaveable(loading) { mutableStateOf(disclosure.name) }
    JoinedList {
        piece {
            SwitchRow(
                title = stringResource(R.string.settings_agent_disclosure_title),
                modifier = Modifier.setting(Setting.AiDisclosure),
                checked = disclosure.enabled,
                onCheckedChange = { onChange(AiDisclosure(it, name)) },
                subtitle = stringResource(R.string.settings_agent_disclosure_subtitle),
                icon = LocusIcons.Mail,
                enabled = !loading,
            )
        }
        if (disclosure.enabled) {
            piece {
                ProseField(
                    name,
                    { v ->
                        name = v.replace('\n', ' ').take(AiDisclosure.MAX_NAME)
                        onChange(AiDisclosure(true, name))
                    },
                    label = stringResource(R.string.settings_agent_disclosure_name),
                    singleLine = true,
                    supportingText = stringResource(R.string.settings_agent_disclosure_name_hint),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                    modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.md),
                )
            }
        }
    }
}

/** What the lines say now, word for word, or that there are none. */
@Composable
private fun disclosureNote(disclosure: AiDisclosure): String =
    disclosureLines(LocalResources.current, disclosure)?.let { stringResource(R.string.settings_agent_disclosure_note_on, it.email, it.post) }
        ?: stringResource(R.string.settings_agent_disclosure_note_off)

@Composable
private fun InstructionsEditor(saved: String, text: String, onText: (String) -> Unit, onSave: (String) -> Unit) {
    StateSurface(Tone.Neutral) {
        TextArea(
            value = text,
            onValueChange = onText,
            placeholder = stringResource(R.string.settings_agent_instructions_placeholder),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            // The note under the card says what this is; here only the button.
            Box(Modifier.weight(1f))
            TextButton(onClick = { onSave(text) }, enabled = text != saved) { Text(stringResource(R.string.settings_agent_instructions_save)) }
        }
    }
}
