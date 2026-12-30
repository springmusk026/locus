package dev.locus.feature.analytics.limits

import android.content.Context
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.feature.analytics.R
import dev.locus.feature.analytics.largeFont

/** A provider's or agent's facts under its row. */
@Composable
internal fun Facts(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.md), content = content)

/**
 * One limit: its name and how it stands on one line (one under the other at a large font), the share used under them, and
 * when it starts again. [value] is null when [label] says it all.
 */
@Composable
internal fun LimitLine(label: String, value: String?, used: Float?, tone: Tone, resets: String?) = Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
    val figure = @Composable {
        when {
            value == null -> Unit
            tone == Tone.Critical -> Text(value, style = LocusType.rowSupporting, color = Locus.colors.onCriticalContainer)
            tone == Tone.Caution -> Text(value, style = LocusType.rowSupporting, color = Locus.colors.onCautionContainer)
            else -> Text(value, style = LocusType.rowSupporting)
        }
    }
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, Arrangement.spacedBy(Spacing.md)) {
        Column(Modifier.weight(1f)) {
            Text(label, style = LocusType.rowSupporting)
            if (largeFont()) figure()
        }
        if (!largeFont()) figure()
    }
    if (used != null) Meter(used, tone = if (tone == Tone.Neutral) Tone.Brand else tone, size = MeterSize.Small, contentDescription = stringResource(R.string.limits_meter_description, label))
    if (resets != null) SupportingText(resets)
}

/** "Resets 14:00", on a line of its own; null when there's no time or it has passed. */
internal fun resetLine(context: Context, at: Long?, now: Long): String? =
    at?.takeIf { it > now }?.let { context.getString(R.string.limits_resets, LimitWords.resetTime(context, it, now)).replaceFirstChar { c -> c.titlecase(context.resources.configuration.locales[0]) } }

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
