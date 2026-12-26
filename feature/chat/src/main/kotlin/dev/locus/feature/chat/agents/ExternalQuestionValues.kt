package dev.locus.feature.chat.agents

import dev.locus.core.model.withAsciiNumber
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitProblem
import dev.locus.core.data.acp.AcpElicitValue
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.feature.chat.R

/* What the question card's fields hold and say about it (docs/design/external-agents.md, "Questions"). */

/** The form's starting values: the schema's defaults, and "off" for a required yes/no (the switch shows off). */
internal fun startValues(request: AcpElicitation): Map<String, AcpElicitValue> =
    request.defaults() + request.fields.filterIsInstance<AcpElicitField.Bool>().filter { it.required && it.default == null }.associate { it.name to AcpElicitValue.Bool(false) }

/**
 * What a number field holds for [text]: a number, or the text itself, which the field reports as not a number.
 * Arabic digits and decimal marks ("٠٫٧") read as 0-9 and a point. A decimal comma ("0,7", as Spanish and Portuguese write it and their decimal keyboards type it) reads as a point.
 */
internal fun numberValue(field: AcpElicitField.Number, text: String): AcpElicitValue? {
    val t = text.trim().withAsciiNumber()
    if (t.isEmpty()) return null
    return if (field.integer) {
        t.toLongOrNull()?.let(AcpElicitValue::Integer) ?: AcpElicitValue.Text(t)
    } else {
        decimal(t)?.takeIf { it.isFinite() }?.let(AcpElicitValue::Number) ?: AcpElicitValue.Text(t)
    }
}

/**
 * [t] as a decimal number: one comma and no point is a decimal comma ("0,7"), unless exactly three digits
 * follow it ("1,000" may be a thousands separator, so it stays unread rather than becoming 1.0); anything
 * else as Kotlin reads it.
 */
private fun decimal(t: String): Double? =
    if (t.count { it == ',' } == 1 && '.' !in t && !ThousandsComma.matches(t)) t.replace(',', '.').toDoubleOrNull() else t.toDoubleOrNull()

private val ThousandsComma = Regex("""[-+]?[1-9]\d{0,2},\d{3}""")

internal fun AcpElicitValue?.shown(): String = when (this) {
    is AcpElicitValue.Integer -> value.toString()
    is AcpElicitValue.Number -> value.toBigDecimal().stripTrailingZeros().toPlainString()
    else -> ""
}

private fun Double.plain(): String = toBigDecimal().stripTrailingZeros().toPlainString()

@Composable
internal fun rangeText(field: AcpElicitField.Number): String? {
    val min = field.minimum
    val max = field.maximum
    return when {
        min != null && max != null -> stringResource(R.string.external_question_range, min.plain(), max.plain())
        else -> null
    }
}

/** Problems whose words need nothing from the field. */
private val PLAIN_PROBLEMS = mapOf(
    AcpElicitProblem.REQUIRED to R.string.external_question_problem_required,
    AcpElicitProblem.PATTERN to R.string.external_question_problem_pattern,
    AcpElicitProblem.EMAIL to R.string.external_question_problem_email,
    AcpElicitProblem.URI to R.string.external_question_problem_uri,
    AcpElicitProblem.DATE to R.string.external_question_problem_date,
    AcpElicitProblem.DATE_TIME to R.string.external_question_problem_date_time,
    AcpElicitProblem.NOT_A_NUMBER to R.string.external_question_problem_number,
    AcpElicitProblem.NOT_AN_INTEGER to R.string.external_question_problem_integer,
    AcpElicitProblem.NOT_AN_OPTION to R.string.external_question_problem_option,
)

/** Why [field] can't be sent as it is, in words. */
@Composable
internal fun problemText(problem: AcpElicitProblem, field: AcpElicitField): String =
    PLAIN_PROBLEMS[problem]?.let { stringResource(it) } ?: boundText(problem, field)

/** A length, size or count outside the field's bounds, with the bound. */
@Composable
private fun boundText(problem: AcpElicitProblem, field: AcpElicitField): String = when (problem) {
    AcpElicitProblem.TOO_SHORT -> stringResource(R.string.external_question_problem_too_short, (field as? AcpElicitField.Text)?.minLength ?: 0)
    AcpElicitProblem.TOO_LONG -> stringResource(R.string.external_question_problem_too_long, (field as? AcpElicitField.Text)?.maxLength ?: 0)
    AcpElicitProblem.TOO_SMALL -> stringResource(R.string.external_question_problem_too_small, (field as? AcpElicitField.Number)?.minimum?.plain().orEmpty())
    AcpElicitProblem.TOO_LARGE -> stringResource(R.string.external_question_problem_too_large, (field as? AcpElicitField.Number)?.maximum?.plain().orEmpty())
    AcpElicitProblem.TOO_FEW -> stringResource(R.string.external_question_problem_too_few, (field as? AcpElicitField.Multi)?.minItems ?: 0)
    AcpElicitProblem.TOO_MANY -> stringResource(R.string.external_question_problem_too_many, (field as? AcpElicitField.Multi)?.maxItems ?: 0)
    else -> stringResource(R.string.external_question_problem_required)
}

/**
 * Opens [url] (a web address, [AcpElicitation.openable]) in the browser: a browsable view, never back into Locus.
 * False when nothing could open it, so the agent isn't told the user went.
 */
internal fun openInBrowser(context: android.content.Context, url: String): Boolean {
    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
        .addCategory(android.content.Intent.CATEGORY_BROWSABLE)
        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    val own = intent.resolveActivity(context.packageManager)?.packageName == context.packageName
    return !own && runCatching { context.startActivity(intent) }.isSuccess
}
