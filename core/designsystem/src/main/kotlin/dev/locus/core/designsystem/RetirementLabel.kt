package dev.locus.core.designsystem

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import dev.locus.core.model.RetirementPlan
import dev.locus.core.model.RetirementStatus
import java.time.LocalDate
import java.time.ZoneOffset

/*
 * How screens say a model is being retired or was switched off (docs/design/model-retirements.md): the short label
 * on model rows, and the sentence the chat's banner, Settings and scheduled tasks show with their "Switch to" button
 * ([R.string.common_retirement_switch]). Days are UTC calendar days, written in the user's format. Nothing here
 * changes a model: only that button's tap does.
 */

/** The short label on a model row, or none. */
sealed interface RetirementLabel {
    /** A day ahead: "Retiring 14 Jan 2027". */
    data class Retiring(val day: LocalDate) : RetirementLabel

    /** A plan ahead: "Retiring by Dec 2026". */
    data class Planned(val day: LocalDate) : RetirementLabel

    /** Past a firm day. */
    data object SwitchedOff : RetirementLabel

    /** Past a planned day: the maker planned it, so it may be off. */
    data object MayBeOff : RetirementLabel

    /** Only the catalogue's `deprecated` flag is known. */
    data object BeingRetired : RetirementLabel

    companion object {
        /** The label for [status], else [BeingRetired] when the catalogue marks the model [deprecated]. */
        fun of(status: RetirementStatus?, deprecated: Boolean? = null): RetirementLabel? {
            val r = status?.retirement ?: return BeingRetired.takeIf { deprecated == true }
            val firm = r.plan == RetirementPlan.FIRM
            return when {
                status.after -> if (firm) SwitchedOff else MayBeOff
                r.plan == RetirementPlan.PLANNED -> Planned(r.day)
                else -> Retiring(r.day)
            }
        }
    }
}

/** [day] as [skeleton] in the language of [resources]: a calendar day, so read in UTC. */
fun retirementDay(resources: Resources, day: LocalDate, skeleton: String): String =
    formatDateTime(day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), skeleton, resources.configuration.locales[0], ZoneOffset.UTC)

fun retirementLabelText(resources: Resources, label: RetirementLabel): String = when (label) {
    is RetirementLabel.Retiring -> resources.getString(R.string.common_retirement_label_retiring, retirementDay(resources, label.day, DateSkeleton.DAY_MONTH_YEAR))
    is RetirementLabel.Planned -> resources.getString(R.string.common_retirement_label_planned, retirementDay(resources, label.day, DateSkeleton.SHORT_MONTH_YEAR))
    RetirementLabel.SwitchedOff -> resources.getString(R.string.common_retirement_label_off)
    RetirementLabel.MayBeOff -> resources.getString(R.string.common_retirement_label_may_be_off)
    RetirementLabel.BeingRetired -> resources.getString(R.string.common_retirement_label_deprecated)
}

/**
 * What [status] says of [modelName]: who retires it and when, or that it was switched off. A planned retirement says
 * the maker plans (or planned) it, never that it is certainly off.
 */
fun retirementFactText(resources: Resources, status: RetirementStatus, modelName: String): String {
    val r = status.retirement
    val (ahead, past) = when (r.plan) {
        RetirementPlan.FIRM -> R.string.common_retirement_ahead to R.string.common_retirement_off
        RetirementPlan.PLANNED_DAY -> R.string.common_retirement_planned_day_ahead to R.string.common_retirement_planned_day_past
        RetirementPlan.PLANNED -> R.string.common_retirement_planned_ahead to R.string.common_retirement_planned_past
    }
    val day = retirementDay(resources, r.day, if (r.plan == RetirementPlan.PLANNED) DateSkeleton.MONTH_YEAR else DateSkeleton.FULL_DATE)
    return resources.getString(if (status.after) past else ahead, r.maker.label, modelName, day)
}

/** The replacement as a sentence, or to choose another model when the maker names none. */
fun retirementReplacementText(resources: Resources, replacementName: String?): String =
    replacementName?.let { resources.getString(R.string.common_retirement_replacement, it) } ?: resources.getString(R.string.common_retirement_no_replacement)

/** [retirementFactText] and [retirementReplacementText]: the whole sentence for [modelName] under [status]. */
fun retirementNoticeText(resources: Resources, status: RetirementStatus, modelName: String, replacementName: String?): String =
    resources.joinSentences(listOf(retirementFactText(resources, status, modelName), retirementReplacementText(resources, replacementName)))

/** [retirementLabelText] in the composition's language. */
@Composable
fun retirementLabelText(label: RetirementLabel): String = retirementLabelText(LocalResources.current, label)
