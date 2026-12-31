package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.needsyou.ResultItem
import dev.locus.core.designsystem.IconShape
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateTile
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WorkingMark
import dev.locus.core.designsystem.localizedToolActivity
import dev.locus.core.designsystem.relativeTime
import dev.locus.core.designsystem.shortRelativeTime
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.ui.largeFont

/** Two rows of tiles; the rest behind "Show N more". */
private const val HOME_TILES = 4

/** What a tile's tap does. */
internal class HomeTileActions(
    val onOpenChat: (ConversationRow) -> Unit,
    val onOpenTasks: () -> Unit,
    val needsYou: NeedsYouActions,
    /** The tool a chat is using right now, read only inside its tile, so a tool call redraws that tile and not the list. */
    val activeTool: (String) -> String?,
)

/**
 * What works and what finished, two side by side: a chat at work is quiet, a new result has its outcome's colour and says it
 * in words. One alone takes the width, and then has room for the result's first line. At a large font they stack.
 */
@Composable
internal fun HomeTiles(tiles: List<HomeTile>, actions: HomeTileActions, modifier: Modifier = Modifier) {
    var all by rememberSaveable { mutableStateOf(false) }
    val shown = if (all) tiles else tiles.take(HOME_TILES)
    val results = tiles.count { it is HomeTile.Finished }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        shown.chunked(if (largeFont()) 1 else 2).forEach { pair ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                pair.forEach { Tile(it, actions, wide = pair.size == 1, Modifier.weight(1f).fillMaxHeight()) }
            }
        }
        if (tiles.size > HOME_TILES || results > 1) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Box { FoldToggle(tiles.size, HOME_TILES, all) { all = !all } }
                if (results > 1) TextButton(onClick = actions.needsYou.onMarkAllRead) { Text(stringResource(R.string.chat_needs_you_mark_all_read)) }
            }
        }
    }
}

@Composable
private fun Tile(tile: HomeTile, actions: HomeTileActions, wide: Boolean, modifier: Modifier = Modifier) = when (tile) {
    is HomeTile.Working -> StateTile(
        tile.row.shownTitle(),
        // A locked chat's says only that it works.
        if (tile.row.locked) stringResource(R.string.chat_home_working_status)
        else actions.activeTool(tile.row.conversation.id)?.let { localizedToolActivity(it) } ?: stringResource(R.string.chat_home_thinking),
        Tone.Neutral,
        onClick = { actions.onOpenChat(tile.row) },
        modifier = modifier,
    ) {
        // As tall as the others' icon, so the titles of a pair stand on one line.
        Box(Modifier.height(IconSize.tile), contentAlignment = Alignment.CenterStart) { WorkingMark() }
    }
    is HomeTile.Finished -> ResultTile(tile.result, actions.needsYou, wide, modifier)
    is HomeTile.Latest -> StateTile(
        tile.result.title,
        listOfNotNull(shortRelativeTime(tile.result.at), firstLine(tile.result.summary).takeIf { wide }).joinToString(" · "),
        // Read already, and how it went isn't kept: no state to colour.
        Tone.Neutral,
        onClick = { tile.chat?.let(actions.onOpenChat) ?: actions.onOpenTasks() },
        modifier = modifier.says(tile.result.title, relativeTime(tile.result.at), firstLine(tile.result.summary)),
    ) { ShapedIcon(LocusIcons.Clock, tone = Tone.Brand, shape = IconShape.Cookie4, size = IconSize.tile) }
}

/** A result nobody has looked at yet. The tap opens it; the cross only marks it read. */
@Composable
private fun ResultTile(r: ResultItem, actions: NeedsYouActions, wide: Boolean, modifier: Modifier = Modifier) {
    val (icon, tone) = when {
        r.redacted -> LocusIcons.Lock to Tone.Neutral
        r.outcome == TaskRunOutcome.FAILED -> LocusIcons.Alert to Tone.Critical
        r.outcome == TaskRunOutcome.STOPPED -> LocusIcons.Skip to Tone.Caution
        else -> LocusIcons.Check to Tone.Live
    }
    val summary = r.summary?.let(::firstLine)?.takeIf { wide && !r.redacted }
    val title = if (r.redacted) stringResource(R.string.chat_lock_hidden_title) else r.title
    Box(modifier) {
        StateTile(
            title,
            listOfNotNull(resultLine(r), shortRelativeTime(r.at), summary).joinToString(" · "),
            tone,
            onClick = { if (r.redacted) actions.onOpenChat(r.chatId) else actions.onOpenResult(r) },
            modifier = Modifier.fillMaxSize().says(title, resultLine(r), relativeTime(r.at), summary),
        ) { ShapedIcon(icon, tone = tone, shape = if (tone == Tone.Critical) IconShape.Burst else IconShape.Cookie4, size = IconSize.tile) }
        if (!r.redacted) {
            IconButton(onClick = { actions.onMarkRead(r.taskId) }, modifier = Modifier.align(Alignment.TopEnd)) {
                Icon(LocusIcons.Close, contentDescription = stringResource(R.string.chat_needs_you_mark_read, r.title), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** What TalkBack reads: the time in words, where the narrow tile has "5m ago". */
private fun Modifier.says(vararg parts: String?) = semantics { contentDescription = parts.filterNotNull().joinToString(", ") }

/** How it ended, in words; what it did stands in its chat. */
@Composable
private fun resultLine(r: ResultItem): String = stringResource(
    when {
        r.redacted -> R.string.chat_needs_you_result_new
        r.outcome == TaskRunOutcome.FAILED -> R.string.chat_needs_you_result_failed
        r.outcome == TaskRunOutcome.STOPPED -> R.string.chat_needs_you_result_stopped
        else -> R.string.chat_needs_you_result_done
    },
)

/** An answer's first line without its Markdown signs. */
private fun firstLine(text: String): String? = text.lineSequence().map { it.replace(MarkdownSigns, "").trim() }.firstOrNull { it.isNotEmpty() }

private val MarkdownSigns = Regex("[*_#`]")
