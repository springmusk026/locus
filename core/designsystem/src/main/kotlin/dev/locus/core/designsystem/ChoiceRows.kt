package dev.locus.core.designsystem

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role

// Rows that are a choice: the whole row is the control, and TalkBack reads it once with its name and its
// state ("Balanced, radio button, selected"). The RadioButton or Checkbox in it only draws the state:
// given a click handler of its own it would be a second, unnamed focus stop.

/** One option of a single choice: the row is selectable, with the radio button's role and state. */
fun Modifier.radioChoice(selected: Boolean, enabled: Boolean = true, onSelect: () -> Unit): Modifier =
    selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)

/** A yes/no choice: the row is toggleable, with the checkbox's role and state. */
fun Modifier.checkChoice(checked: Boolean, enabled: Boolean = true, onCheckedChange: (Boolean) -> Unit): Modifier =
    toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onCheckedChange)

/**
 * The radio button in a [radioChoice] row: it only shows the state, in the space a tappable one takes
 * (a control with no handler of its own drops its 48dp touch area, which would shift the row's text).
 */
@Composable
fun RowRadio(selected: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Box(modifier.size(Sizes.touchTarget), contentAlignment = Alignment.Center) { RadioButton(selected = selected, onClick = null, enabled = enabled) }
}

/** The checkbox in a [checkChoice] row, like [RowRadio]. */
@Composable
fun RowCheckbox(checked: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Box(modifier.size(Sizes.touchTarget), contentAlignment = Alignment.Center) { Checkbox(checked = checked, onCheckedChange = null, enabled = enabled) }
}

/**
 * A [ListRow] that is one option of a single choice, its radio button at the end (or, with
 * [controlAtStart], in place of a leading tile).
 */
@Composable
fun RadioRow(
    title: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    subtitleMaxLines: Int = 1,
    titleMaxLines: Int = 1,
    enabled: Boolean = true,
    controlAtStart: Boolean = false,
) {
    val control = @Composable { RowRadio(selected, enabled = enabled) }
    ListRow(
        title = title,
        modifier = modifier.radioChoice(selected, enabled, onSelect),
        subtitle = subtitle,
        leading = if (controlAtStart) control else leading,
        trailing = if (controlAtStart) null else ({ control() }),
        subtitleMaxLines = subtitleMaxLines,
        titleMaxLines = titleMaxLines,
        enabled = enabled,
    )
}

/** A [ListRow] that turns something on or off with a checkbox at the end. */
@Composable
fun CheckRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    subtitleMaxLines: Int = 1,
    titleMaxLines: Int = 1,
    enabled: Boolean = true,
) {
    ListRow(
        title = title,
        modifier = modifier.checkChoice(checked, enabled, onCheckedChange),
        subtitle = subtitle,
        leading = leading,
        trailing = { RowCheckbox(checked, enabled = enabled) },
        subtitleMaxLines = subtitleMaxLines,
        titleMaxLines = titleMaxLines,
        enabled = enabled,
    )
}
