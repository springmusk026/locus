package dev.locus.core.designsystem

import android.text.format.DateFormat
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.offset

/**
 * Picks a time of day on the one sheet ([LocusSheet]): Material's clock dial, in the phone's 12- or
 * 24-hour format. [minuteOfDay] is where it starts (minutes after midnight) and [onPick] gets the
 * chosen one when Done is pressed; swiping the sheet away keeps the old time. The dial's state is
 * saved, so turning the phone keeps the time being picked.
 *
 * [clearLabel] with [onClear] adds a way out that isn't a time ("Right after saving").
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimeSheet(
    title: String,
    minuteOfDay: Int,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    clearLabel: String? = null,
    onClear: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val minute = minuteOfDay.mod(MINUTES_PER_DAY)
    val state = rememberTimePickerState(initialHour = minute / 60, initialMinute = minute % 60, is24Hour = DateFormat.is24HourFormat(context))
    LocusSheet(
        title = title,
        onDismiss = onDismiss,
        subtitle = subtitle,
        action = stringResource(R.string.common_done),
        onAction = { onPick(state.hour * 60 + state.minute) },
    ) {
        TimePicker(
            state,
            Modifier.align(Alignment.CenterHorizontally),
            // AM or PM, whichever isn't chosen, on the same grey as the hour or minute that isn't: Material's own is hard to see on dark.
            colors = TimePickerDefaults.colors(periodSelectorContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest),
        )
        if (clearLabel != null && onClear != null) {
            TextButton(onClick = onClear, modifier = Modifier.fillMaxWidth()) { Text(clearLabel) }
        }
    }
}

private const val MINUTES_PER_DAY = 24 * 60

/**
 * Picks a calendar date on the one sheet ([LocusSheet]): Material's month grid in the app's language. [date]
 * is where it starts (null: nothing picked yet), [earliest] the first date that can be picked, and [onPick]
 * gets the chosen one when Done is pressed; swiping the sheet away keeps the old date. Dates, not instants:
 * the picker works in UTC days, so no time zone or clock change can move the day.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DateSheet(
    title: String,
    date: java.time.LocalDate?,
    onPick: (java.time.LocalDate) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    earliest: java.time.LocalDate? = null,
) {
    val first = earliest?.toEpochDay()?.times(DAY_MS)
    val state = androidx.compose.material3.rememberDatePickerState(
        initialSelectedDateMillis = date?.toEpochDay()?.times(DAY_MS),
        selectableDates = object : androidx.compose.material3.SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = first == null || utcTimeMillis >= first
            override fun isSelectableYear(year: Int) = earliest == null || year >= earliest.year
        },
    )
    val picked = state.selectedDateMillis
    LocusSheet(
        title = title,
        onDismiss = onDismiss,
        modifier = modifier,
        subtitle = subtitle,
        action = stringResource(R.string.common_done),
        actionEnabled = picked != null,
        onAction = { picked?.let { onPick(java.time.LocalDate.ofEpochDay(Math.floorDiv(it, DAY_MS))) } },
    ) {
        androidx.compose.material3.DatePicker(
            state,
            // Seven days of 48dp need the sheet's whole width on a small phone: inside its margins Saturday was cut off.
            Modifier.wider(Spacing.xl).fillMaxWidth(),
            title = null,
            headline = null,
            showModeToggle = false,
            colors = androidx.compose.material3.DatePickerDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
        )
    }
}

/** Takes [by] more on each side than its parent offers, over the parent's own margins. */
private fun Modifier.wider(by: Dp): Modifier = layout { measurable, constraints ->
    val extra = by.roundToPx()
    val placeable = measurable.measure(constraints.offset(horizontal = extra * 2))
    layout(placeable.width - extra * 2, placeable.height) { placeable.place(-extra, 0) }
}

private const val DAY_MS = 24 * 60 * 60 * 1000L
