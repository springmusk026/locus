package dev.locus.feature.onboarding

import androidx.compose.foundation.layout.ColumnScope
import dev.locus.core.designsystem.SectionLabel
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.LocusIcons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.core.designsystem.asString

/** A step's name, as large as any page's, and one or two sentences on what it's for. */
@Composable
internal fun StepHeading(title: String, body: String?, modifier: Modifier = Modifier) {
    Column(modifier.padding(horizontal = Spacing.sm, vertical = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Text(title, Modifier.semantics { heading() }, style = LocusType.pageTitle)
        if (body != null) SupportingText(body, style = LocusType.rowTitle)
    }
}

/** One thing to know, in full: the facts are the step's content, so they're never cut. */
@Composable
internal fun Fact(icon: ImageVector, title: String, body: String) {
    ListRow(title, subtitle = body, titleMaxLines = Int.MAX_VALUE, subtitleMaxLines = Int.MAX_VALUE, leading = { ShapedIcon(icon) }, strong = true)
}

/** One question or group of a step: its heading close to what it names. */
@Composable
internal fun StepGroup(label: String, action: String? = null, onAction: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) = Column {
    SectionLabel(label, action = action, large = true, onAction = onAction)
    content()
}

/** Something more to add: an offer, which opens its form or list. */
@Composable
internal fun AddRow(title: String, icon: ImageVector, onClick: () -> Unit) = JoinedList(color = MaterialTheme.colorScheme.secondaryContainer) {
    piece {
        ListRow(title, onClick = onClick, titleMaxLines = 2, leading = { Icon(icon, contentDescription = null) }, trailing = { Icon(LocusIcons.Add, contentDescription = null) })
    }
}

/** The state of a one-off action beside the form it belongs to, in words; an error is never cut. */
@Composable
internal fun JobStatus(job: Job, running: String, modifier: Modifier = Modifier) {
    val (text, tone) = when {
        job.running -> running to Tone.Neutral
        job.error != null -> job.error.asString() to Tone.Critical
        job.result != null -> job.result.asString() to Tone.Live
        else -> return
    }
    WrappingStatusLine(text, tone, modifier, maxLines = Int.MAX_VALUE)
}

/** A quiet panel for command output and fingerprints. */
@Composable
internal fun OutputBlock(text: String, modifier: Modifier = Modifier) {
    CodeSurface(modifier.fillMaxWidth()) {
        Text(text, Modifier.padding(Spacing.md), style = LocusType.mono)
    }
}
