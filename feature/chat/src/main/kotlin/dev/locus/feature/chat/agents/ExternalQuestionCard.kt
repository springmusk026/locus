package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import dev.locus.core.data.acp.AcpElicitAnswer
import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitProblem
import dev.locus.core.data.acp.AcpElicitValue
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.designsystem.AccentTile
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.ChipFlow
import dev.locus.core.designsystem.ChipVariant
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.accentFor
import dev.locus.core.model.AgentControlTools
import dev.locus.core.ui.largeFont
import dev.locus.feature.chat.R

/** What the question card's buttons do: answer (accept, decline or cancel), and for a link, open it and say done. */
internal class ExternalQuestionActions(
    val onAnswer: (id: Long, answer: AcpElicitAnswer) -> Unit = { _, _ -> },
    /** An opened link's Done: the card goes. */
    val onDone: (id: Long) -> Unit = {},
)

/**
 * The agent asks the user something (ACP `elicitation/create`, docs/design/external-agents.md, "Questions"): a form
 * of text, choice, yes/no and number fields, or a link to open. Send answers it, Decline says no, Not now leaves it
 * unanswered (cancel). Nothing is sent that the form's schema refuses; the field says why.
 */
@Composable
internal fun ExternalQuestionCard(question: ExternalQuestion, agentName: String, actions: ExternalQuestionActions) {
    val brand = androidx.compose.material3.MaterialTheme.colorScheme.primary
    LocusCard(
        Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        glow = brand,
        outline = brand.copy(alpha = Emphasis.toneOutline),
    ) {
        val request = question.request
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!largeFont()) {
                val (accent, icon) = accentFor(AgentControlTools.ASK_USER)
                AccentTile(accent, icon, size = IconSize.tileSmall, modifier = Modifier.padding(end = Spacing.md))
            }
            Column(Modifier.weight(1f)) {
                val title = if (request.mode == AcpElicitation.Mode.URL) R.string.external_link_title else R.string.external_question_title
                Text(stringResource(title, agentName), style = LocusType.cardTitle)
                val message = request.message.ifBlank { request.title.orEmpty() }
                if (message.isNotBlank()) SupportingText(message, style = LocusType.rowSupporting, maxLines = 8)
                request.description?.takeIf { it.isNotBlank() && it != message }?.let { SupportingText(it, maxLines = 4) }
            }
        }
        when {
            request.mode == AcpElicitation.Mode.URL -> LinkBody(question, agentName, actions)
            !request.answerable -> Unsupported(question, agentName, actions)
            else -> FormBody(question, actions)
        }
    }
}

@Composable
private fun FormBody(question: ExternalQuestion, actions: ExternalQuestionActions) {
    val request = question.request
    var values by remember(question.id) { mutableStateOf(startValues(request)) }
    // What's typed in number fields, as typed: "1." is on the way to a number, not one yet.
    var typed by remember(question.id) { mutableStateOf(request.fields.filterIsInstance<AcpElicitField.Number>().associate { f -> f.name to values[f.name].shown() }) }
    var tried by remember(question.id) { mutableStateOf(false) }
    val problems = request.problems(values)
    Column(Modifier.fillMaxWidth().padding(top = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        request.fields.forEach { field ->
            val problem = problems[field.name]?.takeIf { tried }
            val set = { v: AcpElicitValue? -> values = if (v == null) values - field.name else values + (field.name to v) }
            when (field) {
                is AcpElicitField.Text -> TextInput(field, (values[field.name] as? AcpElicitValue.Text)?.value.orEmpty(), problem) { set(AcpElicitValue.Text(it)) }
                is AcpElicitField.Choice -> ChoiceInput(field, (values[field.name] as? AcpElicitValue.Text)?.value, problem) { set(it?.let(AcpElicitValue::Text)) }
                is AcpElicitField.Multi -> MultiInput(field, (values[field.name] as? AcpElicitValue.Many)?.values.orEmpty(), problem) { set(AcpElicitValue.Many(it)) }
                is AcpElicitField.Number -> NumberInput(field, typed[field.name].orEmpty(), problem) { text ->
                    typed = typed + (field.name to text)
                    set(numberValue(field, text))
                }
                is AcpElicitField.Bool -> BoolInput(field, (values[field.name] as? AcpElicitValue.Bool)?.value == true, problem) { set(AcpElicitValue.Bool(it)) }
            }
        }
    }
    QuestionButtons(
        primary = stringResource(R.string.external_question_send),
        onPrimary = {
            if (problems.isEmpty()) {
                actions.onAnswer(question.id, AcpElicitAnswer.Accept(values.filterValues { !it.empty }))
            } else {
                tried = true
            }
        },
        onDecline = { actions.onAnswer(question.id, AcpElicitAnswer.Decline) },
        onNotNow = { actions.onAnswer(question.id, AcpElicitAnswer.Cancel) },
    )
    if (tried && problems.isNotEmpty()) WrappingStatusLine(stringResource(R.string.external_question_fix), Tone.Critical, Modifier.padding(top = Spacing.xs), maxLines = 4)
}

/** A form with a required field Locus can't show: it can only be declined (the spec forbids guessing a control). */
@Composable
private fun Unsupported(question: ExternalQuestion, agentName: String, actions: ExternalQuestionActions) {
    SupportingText(stringResource(R.string.external_question_unsupported, agentName), Modifier.padding(top = Spacing.sm))
    QuestionButtons(
        primary = stringResource(R.string.external_question_decline),
        onPrimary = { actions.onAnswer(question.id, AcpElicitAnswer.Decline) },
        onDecline = null,
        onNotNow = { actions.onAnswer(question.id, AcpElicitAnswer.Cancel) },
    )
}

/**
 * A link the agent wants opened (a sign-in, a payment page): the whole address and its host shown before anything
 * opens, a warning when the host needs a second look, and it opens in the browser, never inside Locus.
 */
@Composable
private fun LinkBody(question: ExternalQuestion, agentName: String, actions: ExternalQuestionActions) {
    val request = question.request
    val url = request.url.orEmpty()
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    Column(Modifier.fillMaxWidth().padding(top = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Text(stringResource(R.string.external_link_host, request.host ?: url), style = LocusType.rowTitle)
        CommandBlock(url, wrap = true)
        if (request.suspicious) WrappingStatusLine(stringResource(R.string.external_link_warning), Tone.Critical, maxLines = 4)
    }
    if (question.opened) {
        SupportingText(stringResource(R.string.external_link_waiting, agentName), Modifier.padding(top = Spacing.sm))
        ActionRow(Modifier.padding(top = Spacing.sm), contentPadding = PaddingValues()) {
            OutlinedButton(onClick = { actions.onDone(question.id) }) { Text(stringResource(R.string.external_link_done)) }
        }
        return
    }
    QuestionButtons(
        primary = stringResource(R.string.external_link_open),
        onPrimary = {
            // Accepted first: the agent hears the user consented, then the browser opens the address shown above.
            actions.onAnswer(question.id, AcpElicitAnswer.Accept(emptyMap()))
            runCatching { uri.openUri(url) }
        },
        onDecline = { actions.onAnswer(question.id, AcpElicitAnswer.Decline) },
        onNotNow = { actions.onAnswer(question.id, AcpElicitAnswer.Cancel) },
    )
}

/** Not now, Decline, then the filled [primary]; stacked full width at a large font, as the permission card. */
@Composable
private fun QuestionButtons(primary: String, onPrimary: () -> Unit, onDecline: (() -> Unit)?, onNotNow: () -> Unit) {
    val haptics = dev.locus.core.designsystem.rememberLocusHaptics()
    val send = { haptics.confirm(); onPrimary() }
    if (largeFont()) {
        Column(Modifier.fillMaxWidth().padding(top = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Button(onClick = send, modifier = Modifier.fillMaxWidth()) { Text(primary) }
            onDecline?.let { OutlinedButton(onClick = it, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.external_question_decline)) } }
            TextButton(onClick = onNotNow, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.external_question_not_now)) }
        }
    } else {
        ActionRow(Modifier.padding(top = Spacing.sm), contentPadding = PaddingValues()) {
            TextButton(onClick = onNotNow) { Text(stringResource(R.string.external_question_not_now)) }
            onDecline?.let { OutlinedButton(onClick = it) { Text(stringResource(R.string.external_question_decline)) } }
            Button(onClick = send) { Text(primary) }
        }
    }
}

/** The field's label, saying "(optional)" when it may be left empty. */
@Composable
private fun fieldLabel(field: AcpElicitField): String = if (field.required) field.label else stringResource(R.string.external_question_optional, field.label)

@Composable
private fun FieldLabel(field: AcpElicitField) {
    Text(fieldLabel(field), style = LocusType.rowTitle)
    field.description?.takeIf { it.isNotBlank() }?.let { SupportingText(it, maxLines = 4) }
}

@Composable
private fun TextInput(field: AcpElicitField.Text, value: String, problem: AcpElicitProblem?, onChange: (String) -> Unit) {
    Column {
        FieldLabel(field)
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth().padding(top = Spacing.xxs),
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
        )
    }
}

@Composable
private fun NumberInput(field: AcpElicitField.Number, value: String, problem: AcpElicitProblem?, onChange: (String) -> Unit) {
    Column {
        FieldLabel(field)
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth().padding(top = Spacing.xxs),
            isError = problem != null,
            supportingText = (problem?.let { problemText(it, field) } ?: rangeText(field))?.let { { Text(it) } },
            keyboardOptions = KeyboardOptions(keyboardType = if (field.integer) KeyboardType.Number else KeyboardType.Decimal),
            singleLine = true,
        )
    }
}

/** One choice: chips, the picked one checked. Tapping it again clears an optional choice. */
@Composable
private fun ChoiceInput(field: AcpElicitField.Choice, value: String?, problem: AcpElicitProblem?, onChange: (String?) -> Unit) {
    Column {
        FieldLabel(field)
        ChipFlow {
            field.options.forEach { o ->
                LocusChip(o.title, variant = ChipVariant.Filter, selected = o.value == value, onClick = { onChange(if (o.value == value && !field.required) null else o.value) })
            }
        }
        field.options.firstOrNull { it.value == value }?.description?.let { SupportingText(it, Modifier.padding(top = Spacing.xxs), maxLines = 3) }
        problem?.let { WrappingStatusLine(problemText(it, field), Tone.Critical, Modifier.padding(top = Spacing.xxs), maxLines = 3) }
    }
}

/** Yes or no: the whole row toggles, lined up with the other fields (a [dev.locus.core.designsystem.SwitchRow] brings a list row's inset). */
@Composable
private fun BoolInput(field: AcpElicitField.Bool, checked: Boolean, problem: AcpElicitProblem?, onChange: (Boolean) -> Unit) {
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
        androidx.compose.material3.Switch(checked = checked, onCheckedChange = null)
    }
}

/** Several choices: checkboxes. */
@Composable
private fun MultiInput(field: AcpElicitField.Multi, picked: List<String>, problem: AcpElicitProblem?, onChange: (List<String>) -> Unit) {
    Column {
        FieldLabel(field)
        field.options.forEach { o ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget)
                    .toggleable(value = o.value in picked, role = Role.Checkbox) { on -> onChange(if (on) picked + o.value else picked - o.value) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = o.value in picked, onCheckedChange = null)
                Column(Modifier.padding(start = Spacing.sm)) {
                    Text(o.title, style = LocusType.rowSupporting)
                    o.description?.let { SupportingText(it, maxLines = 2) }
                }
            }
        }
        problem?.let { WrappingStatusLine(problemText(it, field), Tone.Critical, maxLines = 3) }
    }
}

/** The form's starting values: the schema's defaults, and "off" for a required yes/no (the switch shows off). */
private fun startValues(request: AcpElicitation): Map<String, AcpElicitValue> =
    request.defaults() + request.fields.filterIsInstance<AcpElicitField.Bool>().filter { it.required && it.default == null }.associate { it.name to AcpElicitValue.Bool(false) }

/** What a number field holds for [text]: a number, or the text itself, which the field reports as not a number. */
internal fun numberValue(field: AcpElicitField.Number, text: String): AcpElicitValue? {
    val t = text.trim()
    if (t.isEmpty()) return null
    return if (field.integer) {
        t.toLongOrNull()?.let(AcpElicitValue::Integer) ?: AcpElicitValue.Text(t)
    } else {
        t.toDoubleOrNull()?.takeIf { it.isFinite() }?.let(AcpElicitValue::Number) ?: AcpElicitValue.Text(t)
    }
}

private fun AcpElicitValue?.shown(): String = when (this) {
    is AcpElicitValue.Integer -> value.toString()
    is AcpElicitValue.Number -> value.toBigDecimal().stripTrailingZeros().toPlainString()
    else -> ""
}

private fun Double.plain(): String = toBigDecimal().stripTrailingZeros().toPlainString()

@Composable
private fun rangeText(field: AcpElicitField.Number): String? {
    val min = field.minimum
    val max = field.maximum
    return when {
        min != null && max != null -> stringResource(R.string.external_question_range, min.plain(), max.plain())
        else -> null
    }
}

@Composable
private fun problemText(problem: AcpElicitProblem, field: AcpElicitField): String = when (problem) {
    AcpElicitProblem.REQUIRED -> stringResource(R.string.external_question_problem_required)
    AcpElicitProblem.TOO_SHORT -> stringResource(R.string.external_question_problem_too_short, (field as? AcpElicitField.Text)?.minLength ?: 0)
    AcpElicitProblem.TOO_LONG -> stringResource(R.string.external_question_problem_too_long, (field as? AcpElicitField.Text)?.maxLength ?: 0)
    AcpElicitProblem.PATTERN -> stringResource(R.string.external_question_problem_pattern)
    AcpElicitProblem.EMAIL -> stringResource(R.string.external_question_problem_email)
    AcpElicitProblem.URI -> stringResource(R.string.external_question_problem_uri)
    AcpElicitProblem.DATE -> stringResource(R.string.external_question_problem_date)
    AcpElicitProblem.DATE_TIME -> stringResource(R.string.external_question_problem_date_time)
    AcpElicitProblem.NOT_A_NUMBER -> stringResource(R.string.external_question_problem_number)
    AcpElicitProblem.NOT_AN_INTEGER -> stringResource(R.string.external_question_problem_integer)
    AcpElicitProblem.TOO_SMALL -> stringResource(R.string.external_question_problem_too_small, (field as? AcpElicitField.Number)?.minimum?.plain().orEmpty())
    AcpElicitProblem.TOO_LARGE -> stringResource(R.string.external_question_problem_too_large, (field as? AcpElicitField.Number)?.maximum?.plain().orEmpty())
    AcpElicitProblem.NOT_AN_OPTION -> stringResource(R.string.external_question_problem_option)
    AcpElicitProblem.TOO_FEW -> stringResource(R.string.external_question_problem_too_few, (field as? AcpElicitField.Multi)?.minItems ?: 0)
    AcpElicitProblem.TOO_MANY -> stringResource(R.string.external_question_problem_too_many, (field as? AcpElicitField.Multi)?.maxItems ?: 0)
}

/** A text field allowing at most this many characters is one line. */
private const val SINGLE_LINE_CHARS = 80
private const val TEXT_LINES = 4
