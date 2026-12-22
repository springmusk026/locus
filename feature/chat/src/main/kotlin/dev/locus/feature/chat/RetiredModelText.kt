package dev.locus.feature.chat

import android.content.res.Resources
import dev.locus.core.designsystem.DateSkeleton
import dev.locus.core.llm.LlmErrorText
import dev.locus.core.designsystem.retirementDay
import java.time.LocalDate

/**
 * A request to a model its maker retired ([LlmErrorText.Kind.MODEL_SWITCHED_OFF], [LlmErrorText.Kind.MODEL_PLANNED_OFF]),
 * in the user's language with the day in their format (docs/design/model-retirements.md). [v] is the maker, the
 * model and the replacement, the maker already worded as [llmErrorInWords] words a provider.
 */
internal fun retiredModelInWords(resources: Resources, text: LlmErrorText, v: List<String>): String {
    val day = text.day?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val planned = text.kind == LlmErrorText.Kind.MODEL_PLANNED_OFF
    return when {
        day == null -> resources.getString(if (planned) R.string.chat_error_model_planned_off_no_day else R.string.chat_error_model_switched_off_no_day, v[0], v[1], v[2])
        planned -> resources.getString(R.string.chat_error_model_planned_off, v[0], v[1], retirementDay(resources, day, DateSkeleton.MONTH_YEAR), v[2])
        else -> resources.getString(R.string.chat_error_model_switched_off, v[0], v[1], retirementDay(resources, day, DateSkeleton.FULL_DATE), v[2])
    }
}
