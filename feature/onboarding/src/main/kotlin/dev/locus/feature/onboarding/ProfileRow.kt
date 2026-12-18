package dev.locus.feature.onboarding

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.RowCheckbox

/** One choice on the privacy step: the whole row picks it, and TalkBack reads it as one radio button. */
@Composable
internal fun ProfileRow(title: String, summary: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .selectable(selected = selected, onClick = onSelect, role = Role.RadioButton)
            .padding(horizontal = Spacing.sm, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f).padding(start = Spacing.xs, end = Spacing.sm)) {
            Text(title, style = LocusType.rowTitle)
            SupportingText(summary, style = LocusType.rowSupporting)
        }
    }
}

/** The privacy consent: the card is the checkbox, so TalkBack reads the text with its checked state, once. */
@Composable
internal fun ConsentCard(checked: Boolean, onChange: (Boolean) -> Unit) {
    LocusCard(
        // The card is the checkbox: TalkBack reads the consent text with its checked state, once.
        Modifier.semantics {
            role = Role.Checkbox
            toggleableState = ToggleableState(checked)
        },
        outline = if (checked) MaterialTheme.colorScheme.primary.copy(alpha = Emphasis.toneOutline) else null,
        onClick = { onChange(!checked) },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RowCheckbox(checked)
            Text(
                stringResource(R.string.onboarding_privacy_consent),
                Modifier.padding(start = Spacing.xs),
                style = LocusType.rowSupporting,
            )
        }
    }
}
