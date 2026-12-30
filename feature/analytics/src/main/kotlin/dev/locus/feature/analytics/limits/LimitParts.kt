package dev.locus.feature.analytics.limits

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText

/** A provider's or agent's facts under its row. */
@Composable
internal fun Facts(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.xs), content = content)

/** What couldn't be read and why, apart from the quiet notes: the figures beside it are older than they look. */
@Composable
internal fun Problem(text: String) = Text(text, style = LocusType.rowSupporting, color = Locus.colors.onCautionContainer)

@Composable
internal fun Checking(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        InlineSpinner(size = IconSize.small)
        SupportingText(text, style = LocusType.rowSupporting)
    }
}
