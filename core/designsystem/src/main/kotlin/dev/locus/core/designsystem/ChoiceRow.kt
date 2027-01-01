package dev.locus.core.designsystem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign

/**
 * One of two to four short choices, always in view, as Material's connected buttons: Once / This chat / Always on a request
 * ([tone] Caution), System / Light / Dark in Settings (Brand). The chosen one takes the tone's solid colour. [label] is what is being chosen, for TalkBack; a heading or a line above says it on screen.
 *
 * The others are the card's colour, which shows on the page and on a state's fill. In a card, pass [onCard]: they take a
 * quiet button's.
 *
 * At a large font the choices don't fit side by side: one row shows the chosen one and opens the list, so what stands
 * below stays in view.
 */
@Composable
fun ChoiceRow(
    label: String,
    choices: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    tone: Tone = Tone.Brand,
    enabled: Boolean = true,
    onCard: Boolean = false,
) {
    val container = if (onCard) MaterialTheme.colorScheme.secondaryContainer else Locus.colors.card
    val haptics = rememberLocusHaptics()
    // A tick only when the choice moves: tapping the chosen one changes nothing.
    val select: (Int) -> Unit = { i -> if (i != selected) { haptics.tick(); onSelect(i) } }
    if (isLargeFont()) {
        ChoiceMenu(label, choices, selected, select, enabled, container, modifier)
        return
    }
    val colors = ToggleButtonDefaults.colors(
        containerColor = container, contentColor = MaterialTheme.colorScheme.onSurface,
        checkedContainerColor = tone.color(), checkedContentColor = if (tone == Tone.Brand) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.background,
    )
    Row(
        // As tall as the tallest, so a label on two lines doesn't stand out of the row.
        modifier.fillMaxWidth().height(IntrinsicSize.Max).selectableGroup().semantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(Spacing.xxs),
    ) {
        choices.forEachIndexed { i, choice ->
            ToggleButton(
                checked = i == selected,
                onCheckedChange = { select(i) },
                modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = Sizes.touchTarget).semantics {
                    role = Role.RadioButton
                    this.selected = i == selected
                },
                enabled = enabled,
                shapes = when (i) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    choices.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
                colors = colors,
                contentPadding = PaddingValues(Spacing.sm),
            ) { Text(choice, style = LocusType.label, textAlign = TextAlign.Center) }
        }
    }
}

/** [ChoiceRow] at a large font: the chosen one, which opens the others under it and closes again once one is picked. */
@Composable
private fun ChoiceMenu(label: String, choices: List<String>, selected: Int, onSelect: (Int) -> Unit, enabled: Boolean, container: Color, modifier: Modifier = Modifier) {
    var open by rememberSaveable { mutableStateOf(false) }
    val state = stringResource(if (open) R.string.common_expanded else R.string.common_collapsed)
    JoinedList(modifier.selectableGroup(), color = container) {
        piece {
            ListRow(
                choices.getOrElse(selected) { label },
                Modifier.semantics { contentDescription = listOfNotNull(label, choices.getOrNull(selected)).joinToString(", "); stateDescription = state },
                onClick = { open = !open },
                trailing = { Icon(LocusIcons.Disclosure, contentDescription = null, modifier = Modifier.rotate(disclosureTurn(open))) },
                enabled = enabled,
                strong = true,
            )
        }
        if (open) choices.forEachIndexed { i, choice ->
            piece { RadioRow(choice, i == selected, { onSelect(i); open = false }, enabled = enabled) }
        }
    }
}
