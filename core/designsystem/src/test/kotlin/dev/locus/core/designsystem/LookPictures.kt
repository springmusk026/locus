package dev.locus.core.designsystem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

// The parts of the joined look, as ComponentScreenshots draws them. They live here, not beside the parts, so their sample
// words aren't counted as the app's text (HardcodedTextGuardTest).

@Composable
private fun LookSurface(content: @Composable ColumnScope.() -> Unit) = Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.background) {
    Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.md), content = content)
}

/** A request, a failure with a second one joined to it, a finished tile beside a running one, and the user's own choice. */
@Composable
internal fun StateSurfacePreview() = LookSurface {
    StateSurface(Tone.Caution, quietEnd = true) {
        StateHeader("Run this command?", Tone.Caution, label = "Ship garden-app 2.4", icon = LocusIcons.Terminal)
        Text("git push origin main --follow-tags", Modifier.padding(top = Spacing.lg), style = LocusType.command)
        SupportingText("In garden-app, on this phone", Modifier.padding(top = Spacing.xs), style = LocusType.rowSupporting)
        ChoiceRow("Allow git push", listOf("Once", "This chat", "Always"), 0, {}, Modifier.padding(top = Spacing.lg), tone = Tone.Caution)
        JoinedButtons(ButtonSpec("Deny", {}), ButtonSpec("Allow", {}), Modifier.padding(top = Spacing.lg), stack = false)
        TextButton(onClick = {}, Modifier.align(Alignment.CenterHorizontally)) { Text("Details") }
    }
    Column {
        StateSurface(Tone.Critical, index = 0, count = 2) {
            StateHeader("Backup watch", Tone.Critical, label = "Failed 20 min ago", icon = LocusIcons.Alert, trailing = { InlineSwitch(true, {}, "Run") })
            Text("The disk on nas.local is full.", Modifier.padding(top = Spacing.md), style = LocusType.body)
            SupportingText("Every 6 hours", style = LocusType.rowSupporting)
            JoinedButtons(ButtonSpec("Open the run", {}), ButtonSpec("Run again", {}), Modifier.padding(top = Spacing.lg))
        }
        StateSurface(Tone.Critical, index = 1, count = 2) { StateHeader("Price watch", Tone.Critical, label = "Failed yesterday") }
    }
    TilePair("Reading a page", "2 hours ago")
    TilePair("Working", "Running a command")
    StateSurface(Tone.Brand) {
        Text("New chats use", style = LocusType.label)
        Text("Claude Opus 5.5", style = LocusType.bigValue)
        MainButton("Change model", {}, Modifier.fillMaxWidth().padding(top = Spacing.xl))
    }
}

/** What runs and what just finished, side by side: the same height with one line on the left and two on the right. */
@Composable
private fun TilePair(running: String, finished: String) =
    Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        StateTile("Compare hotels", running, Tone.Neutral, {}, Modifier.weight(1f).fillMaxHeight()) { WorkingMark() }
        StateTile("Morning news", finished, Tone.Live, {}, Modifier.weight(1f).fillMaxHeight()) { ShapedIcon(LocusIcons.Check, tone = Tone.Live, shape = IconShape.Cookie4, size = Spacing.xxl) }
    }

/** Joined lists (a result with its files, rows with shaped icons, offers), the doors, the choice and the buttons. */
@Composable
internal fun JoinedPartsPreview() = LookSurface {
    JoinedBar(
        listOf(
            JoinedDoor("Library", LocusIcons.Library, "Library", attention = true) {}, JoinedDoor("Tasks", LocusIcons.Clock, "Tasks") {},
            JoinedDoor("Workspace", LocusIcons.Folder, "Workspace") {}, JoinedDoor("Activity", LocusIcons.Activity, "Activity") {}, JoinedDoor("Insights", ChatGlyphs.Chart, "Insights") {},
        ),
    )
    JoinedBar(
        listOf(
            JoinedDoor("Memory", LocusIcons.Note, "Memory") {}, JoinedDoor("Skills", LocusIcons.Library, "Skills, 1 needs you", attention = true) {},
            JoinedDoor("Prompts", LocusIcons.Prompt, "Prompts") {}, JoinedDoor("Connectors", LocusIcons.Plug, "Connectors, 2 need you", attention = true) {},
        ),
        selected = 1, label = "Show",
    )
    JoinedList {
        resultHeader("44 tests passed", "Done in 5m 12s · 3 files changed")
        piece { ListRow("payment.ts", subtitle = "garden-app/src/checkout", onClick = {}, strong = true) }
        piece { ListRow("refund.ts", subtitle = "garden-app/src/checkout", onClick = {}, strong = true) }
    }
    JoinedButtons(ButtonSpec("Undo all", {}), ButtonSpec("Review changes", {}))
    SectionLabel("Theme", large = true)
    ChoiceRow("Theme", listOf("System", "Light", "Dark"), 0, {})
    SectionLabel("How Locus works", large = true)
    JoinedList {
        for ((i, name) in listOf("Agent", "Permissions", "Voice").withIndex()) piece {
            ListRow(name, subtitle = "What it does now", leading = { ShapedIcon(LocusIcons.Note, shape = IconShape.entries[i + 1]) }, trailing = { RowChevron() }, onClick = {}, strong = true)
        }
    }
    // Offers, placed one by one as a lazy list with mixed items does.
    val offer = MaterialTheme.colorScheme.secondaryContainer
    Column {
        JoinedPiece(0, 2, color = offer) { ListRow("Morning digest", subtitle = "Every day at 7:00", leading = { Icon(LocusIcons.Sunrise, null) }, trailing = { Icon(LocusIcons.Add, null) }, onClick = {}) }
        JoinedPiece(1, 2, color = offer) { ListRow("News digest", subtitle = "Every day at 7:00", leading = { Icon(LocusIcons.Note, null) }, trailing = { Icon(LocusIcons.Add, null) }, onClick = {}) }
    }
    MainButton("New task", {}, Modifier.fillMaxWidth(), icon = LocusIcons.Add, tonal = true)
    MainButton("Remove provider", {}, Modifier.fillMaxWidth(), tonal = true, tone = Tone.Critical)
    MainButton("Saving", {}, Modifier.fillMaxWidth(), busy = true)
}
