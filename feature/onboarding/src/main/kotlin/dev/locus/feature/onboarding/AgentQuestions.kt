package dev.locus.feature.onboarding

import androidx.compose.foundation.layout.ColumnScope
import dev.locus.core.designsystem.ChoiceRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import dev.locus.core.designsystem.ProseField
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import dev.locus.core.designsystem.ChipVariant
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.Spacing

/** Its name, how it talks and works, and what for. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.AgentQuestions(viewModel: OnboardingViewModel) {
    val a = viewModel.answers
    ProseField(
        a.agentName,
        { v -> viewModel.editAnswers { it.copy(agentName = v.take(NAME_LENGTH)) } },
        label = stringResource(R.string.onboarding_identity_agent_name),
        singleLine = true,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
    )
    StepGroup(stringResource(R.string.onboarding_identity_style_question)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            TalkStyle.entries.forEach { s ->
                Choice(stringResource(s.labelRes), selected = a.style == s) { viewModel.editAnswers { it.copy(style = s) } }
            }
        }
    }
    val how = stringResource(R.string.onboarding_identity_autonomy_question)
    StepGroup(how) {
        ChoiceRow(how, Autonomy.entries.map { stringResource(it.labelRes) }, a.autonomy.ordinal, { i -> viewModel.editAnswers { it.copy(autonomy = Autonomy.entries[i]) } })
        Hint(stringResource(R.string.onboarding_identity_autonomy_hint, stringResource(a.autonomy.summaryRes)), Modifier.padding(top = Spacing.sm))
    }
    StepGroup(stringResource(R.string.onboarding_identity_areas_label)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            HelpArea.entries.forEach { area ->
                Choice(stringResource(area.labelRes), selected = area in a.areas) {
                    viewModel.editAnswers { it.copy(areas = if (area in it.areas) it.areas - area else it.areas + area) }
                }
            }
        }
    }
}

@Composable
internal fun ColumnScope.AboutYou(viewModel: OnboardingViewModel, more: Boolean) {
    val a = viewModel.answers
    StepGroup(stringResource(R.string.onboarding_identity_about_label)) {
        Field(a.userName, stringResource(R.string.onboarding_identity_user_name), words = true) { v -> viewModel.editAnswers { it.copy(userName = v) } }
    }
    Field(a.callMe, stringResource(R.string.onboarding_identity_call_me), words = true, placeholder = a.userName.substringBefore(' ')) { v -> viewModel.editAnswers { it.copy(callMe = v) } }
    if (!more) return
    Field(a.timeZone, stringResource(R.string.onboarding_identity_time_zone)) { v -> viewModel.editAnswers { it.copy(timeZone = v) } }
    Field(a.language, stringResource(R.string.onboarding_identity_language), words = true) { v -> viewModel.editAnswers { it.copy(language = v) } }
    Field(a.location, stringResource(R.string.onboarding_identity_location), words = true) { v -> viewModel.editAnswers { it.copy(location = v) } }
}

@Composable
internal fun PersonaRules(viewModel: OnboardingViewModel) {
    val a = viewModel.answers
    StepGroup(stringResource(R.string.onboarding_identity_rules_label)) {
        Rules(a.always, stringResource(R.string.onboarding_identity_always), stringResource(R.string.onboarding_identity_always_placeholder)) { v -> viewModel.editAnswers { it.copy(always = v) } }
    }
    Rules(a.never, stringResource(R.string.onboarding_identity_never), stringResource(R.string.onboarding_identity_never_placeholder)) { v -> viewModel.editAnswers { it.copy(never = v) } }
}

@Composable
internal fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    LocusChip(label, variant = ChipVariant.Filter, selected = selected, onClick = onClick)
}

@Composable
private fun Field(
    value: String,
    label: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    words: Boolean = false,
    placeholder: String? = null,
    onChange: (String) -> Unit,
) {
    ProseField(
        value,
        { onChange(it.take(ANSWER_LENGTH)) },
        label = label,
        placeholder = placeholder,
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            capitalization = if (words) KeyboardCapitalization.Words else KeyboardCapitalization.None,
            imeAction = ImeAction.Next,
        ),
        modifier = modifier,
    )
}

@Composable
private fun Rules(value: String, label: String, placeholder: String, onChange: (String) -> Unit) {
    ProseField(
        value,
        { onChange(it.take(RULES_LENGTH)) },
        label = label,
        placeholder = placeholder,
        supportingText = stringResource(R.string.onboarding_identity_rules_hint),
        minLines = 2,
        maxLines = 6,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
    )
}

/** The most each kind of answer holds; they are read at the start of every chat. */
private const val NAME_LENGTH = 40
private const val ANSWER_LENGTH = 80
private const val RULES_LENGTH = 1_000
