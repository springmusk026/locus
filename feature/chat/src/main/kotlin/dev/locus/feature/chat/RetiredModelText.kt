package dev.locus.feature.chat

import android.content.res.Resources
import dev.locus.core.designsystem.DateSkeleton
import dev.locus.core.llm.LlmErrorText
import dev.locus.core.designsystem.joinSentences
import dev.locus.core.designsystem.retirementDay
import dev.locus.core.designsystem.retirementReplacementText
import java.time.LocalDate

/**
 * A request to a model its maker retired ([LlmErrorText.Kind.MODEL_SWITCHED_OFF] and the planned kinds),
 * in the user's language with the day in their format (docs/design/model-retirements.md). [v] is the maker, the
 * model and, if there is one, the replacement, the maker already worded as [llmErrorInWords] words a provider.
 */
internal fun retiredModelInWords(resources: Resources, text: LlmErrorText, v: List<String>): String {
    val day = text.day?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val said = when {
        text.kind == LlmErrorText.Kind.MODEL_SWITCHED_OFF && day == null -> resources.getString(R.string.chat_error_model_switched_off_no_day, v[0], v[1])
        text.kind == LlmErrorText.Kind.MODEL_SWITCHED_OFF -> resources.getString(R.string.chat_error_model_switched_off, v[0], v[1], dayOf(resources, day, DateSkeleton.FULL_DATE))
        day == null -> resources.getString(R.string.chat_error_model_planned_off_no_day, v[0], v[1])
        text.kind == LlmErrorText.Kind.MODEL_PLANNED_OFF_DAY -> resources.getString(R.string.chat_error_model_planned_off_day, v[0], v[1], dayOf(resources, day, DateSkeleton.FULL_DATE))
        else -> resources.getString(R.string.chat_error_model_planned_off, v[0], v[1], dayOf(resources, day, DateSkeleton.MONTH_YEAR))
    }
    return resources.joinSentences(listOf(said, retirementReplacementText(resources, v.getOrNull(2))))
}

private fun dayOf(resources: Resources, day: LocalDate?, skeleton: String): String = day?.let { retirementDay(resources, it, skeleton) }.orEmpty()
