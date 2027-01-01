package dev.locus.feature.chat.agents

import dev.locus.core.designsystem.directedBy
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitOption
import dev.locus.core.data.acp.AcpElicitProblem
import dev.locus.core.designsystem.ChipFlow
import dev.locus.core.designsystem.ChipVariant
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.PasswordField
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.checkChoice
import dev.locus.core.designsystem.radioChoice
import dev.locus.core.ui.LocalAnswerDictation
import dev.locus.feature.chat.R

/* The question card's fields, one per kind (docs/design/external-agents.md, "Questions"). */

/** The field's label, saying "(optional)" when it may be left empty. */
@Composable
internal fun fieldLabel(field: AcpElicitField): String = if (field.required) field.label else stringResource(R.string.external_question_optional, field.label)

@Composable
private fun FieldLabel(field: AcpElicitField, onField: Boolean = false) {
    // A text field says the label itself ([TextInput]); the title above it is then not a stop of its own.
    val label = fieldLabel(field)
    Text(label, if (onField) Modifier.clearAndSetSemantics {} else Modifier, style = LocusType.rowTitle.directedBy(label))
    field.description?.takeIf { it.isNotBlank() }?.let { SupportingText(it) }
}

@Composable
internal fun TextInput(
    field: AcpElicitField.Text,
    value: String,
    problem: AcpElicitProblem?,
    masked: Boolean = field.secret,
    /** The field's text now, for the words dictated into it; null: it has no mic. */
    dictateAfter: (() -> String)? = null,
    onChange: (String) -> Unit,
) {
    if (masked) {
        SecretInput(field, value, problem, onChange)
        return
    }
    val label = fieldLabel(field)
    // An address isn't said the way it's written.
    val mic = dictateAfter?.takeIf { field.format == null }?.let { text -> LocalAnswerDictation.current?.mic(label, text, onChange) }
    Column {
        FieldLabel(field, onField = true)
        mic?.Strip()
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            // The label is drawn above the field; TalkBack reads it on the field, empty or not.
            modifier = Modifier.fillMaxWidth().padding(top = Spacing.xxs).semantics { contentDescription = label },
            trailingIcon = mic?.let { { it.Button() } },
            isError = problem != null,
            supportingText = problem?.let { { Text(problemText(it, field)) } },
            keyboardOptions = KeyboardOptions(
                keyboardType = when (field.format) {
                    "email" -> KeyboardType.Email
                    "uri" -> KeyboardType.Uri
                    else -> KeyboardType.Text
                },
            ),
            singleLine = (field.maxLength ?: Int.MAX_VALUE) <= SINGLE_LINE_CHARS || field.format != null,
            maxLines = TEXT_LINES,
            textStyle = LocusType.body,
        )
    }
}

@Composable
internal fun NumberInput(field: AcpElicitField.Number, value: String, problem: AcpElicitProblem?, onChange: (String) -> Unit) {
    val label = fieldLabel(field)
    Column {
        FieldLabel(field, onField = true)
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            // The label is drawn above the field; TalkBack reads it on the field, empty or not.
            modifier = Modifier.fillMaxWidth().padding(top = Spacing.xxs).semantics { contentDescription = label },
            isError = problem != null,
            supportingText = (problem?.let { problemText(it, field) } ?: rangeText(field))?.let { { Text(it) } },
            keyboardOptions = KeyboardOptions(keyboardType = if (field.integer) KeyboardType.Number else KeyboardType.Decimal),
            singleLine = true,
        )
    }
}

/**
 * A field that asks for a password, token or key ([AcpElicitField.Text.secret]): masked, no suggestions or
 * autocorrect, kept out of screenshots, with a warning that the agent gets what's typed.
 */
@Composable
private fun SecretInput(field: AcpElicitField.Text, value: String, problem: AcpElicitProblem?, onChange: (String) -> Unit) {
    Column {
        field.description?.takeIf { it.isNotBlank() }?.let { SupportingText(it) }
        WrappingStatusLine(stringResource(R.string.external_question_secret), Tone.Caution, Modifier.padding(vertical = Spacing.xxs), maxLines = 4)
        PasswordField(
            value = value,
            onValueChange = onChange,
            label = fieldLabel(field),
            supportingText = problem?.let { problemText(it, field) },
            isError = problem != null,
        )
    }
}

/**
 * One choice: chips, the picked one checked; rows when the agent describes its options, so each can be read before
 * picking. Tapping the picked one again clears an optional choice.
 */
@Composable
internal fun ChoiceInput(field: AcpElicitField.Choice, value: String?, problem: AcpElicitProblem?, onChange: (String?) -> Unit) {
    val pick = { o: AcpElicitOption -> onChange(if (o.value == value && !field.required) null else o.value) }
    Column {
        FieldLabel(field)
        if (field.options.any { !it.description.isNullOrBlank() }) {
            field.options.forEach { o -> OptionRow(o, { RadioButton(selected = o.value == value, onClick = null) }, Modifier.radioChoice(o.value == value) { pick(o) }) }
        } else {
            ChipFlow {
                field.options.forEach { o -> LocusChip(o.title, variant = ChipVariant.Filter, selected = o.value == value, maxLines = Int.MAX_VALUE, onClick = { pick(o) }) }
            }
        }
        problem?.let { WrappingStatusLine(problemText(it, field), Tone.Critical, Modifier.padding(top = Spacing.xxs), maxLines = 3) }
    }
}

/** An option as a row: its [control], its title and all of its description. [modifier] makes the whole row the control. */
@Composable
private fun OptionRow(option: AcpElicitOption, control: @Composable () -> Unit, modifier: Modifier = Modifier) {
    Row(Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget).then(modifier).padding(vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
        control()
        Column(Modifier.padding(start = Spacing.sm)) {
            Text(option.title, style = LocusType.rowSupporting.directedBy(option.title))
            option.description?.takeIf { it.isNotBlank() }?.let { SupportingText(it) }
        }
    }
}

/** Yes or no: the whole row toggles, lined up with the other fields (a [dev.locus.core.designsystem.SwitchRow] brings a list row's inset). */
@Composable
internal fun BoolInput(field: AcpElicitField.Bool, checked: Boolean, problem: AcpElicitProblem?, onChange: (Boolean) -> Unit) {
    val haptics = dev.locus.core.designsystem.rememberLocusHaptics()
    Row(
        Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget)
            .toggleable(value = checked, role = Role.Switch) { haptics.toggle(it); onChange(it) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = Spacing.md)) {
            FieldLabel(field)
            problem?.let { WrappingStatusLine(problemText(it, field), Tone.Critical, maxLines = 3) }
        }
        androidx.compose.material3.Switch(checked = checked, onCheckedChange = null) // design-exception: a form field inside a card, lined up with the other fields; SwitchRow is a list row with its own inset
    }
}

/** Several choices: checkboxes. */
@Composable
internal fun MultiInput(field: AcpElicitField.Multi, picked: List<String>, problem: AcpElicitProblem?, onChange: (List<String>) -> Unit) {
    Column {
        FieldLabel(field)
        field.options.forEach { o ->
            OptionRow(o, { Checkbox(checked = o.value in picked, onCheckedChange = null) }, Modifier.checkChoice(o.value in picked) { on -> onChange(if (on) picked + o.value else picked - o.value) })
        }
        problem?.let { WrappingStatusLine(problemText(it, field), Tone.Critical, maxLines = 3) }
    }
}

/** A text field allowing at most this many characters is one line. */
private const val SINGLE_LINE_CHARS = 80
private const val TEXT_LINES = 4
