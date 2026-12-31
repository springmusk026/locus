package dev.locus.feature.library

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.JoinedPiece
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.Radius
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.fill

/**
 * Something in a kind that waits for the user: a draft to review, a server that didn't start. [onOpen] shows all there is to
 * know about it; [action] is the one thing to do first, and only opens when it is a review.
 */
@Immutable
internal class Waiting(
    val key: String,
    val title: String,
    /** What is the matter, in two or three words. */
    val label: String,
    val body: String,
    val icon: ImageVector,
    val action: String,
    val onOpen: () -> Unit,
    /** Critical for something broken or changed behind Locus's back, else Caution. */
    val tone: Tone = Tone.Caution,
    /** What [action] does when that isn't opening the details; the details then get their own button. */
    val onAction: (() -> Unit)? = null,
)

/**
 * What waits, first in the list: the most pressing one on a filled surface with its button, the rest joined to it in a line
 * each, broken things before reviews.
 */
internal fun LazyListScope.waiting(all: List<Waiting>) {
    val first = all.firstOrNull { it.tone == Tone.Critical } ?: all.firstOrNull() ?: return
    listOf(Tone.Critical, Tone.Caution).forEach { tone ->
        val group = all.filter { it.tone == tone }
        itemsIndexed(group, key = { _, each -> "waiting-${each.key}" }) { i, each ->
            val place = if (i == group.lastIndex) Modifier.padding(bottom = Spacing.sm) else Modifier
            if (each === first) {
                WaitingSurface(each, i, group.size, place)
            } else {
                JoinedPiece(i, group.size, place, color = tone.fill(), corner = Radius.state) {
                    ListRow(
                        each.title, subtitle = each.label, onClick = each.onOpen, strong = true, titleMaxLines = 2, subtitleMaxLines = 2,
                        leading = { ShapedIcon(each.icon, tone = tone) },
                        trailing = { RowChevron() },
                    )
                }
            }
        }
    }
}

@Composable
private fun WaitingSurface(waiting: Waiting, index: Int, count: Int, modifier: Modifier = Modifier) {
    StateSurface(waiting.tone, modifier, index, count) {
        StateHeader(waiting.title, waiting.tone, label = waiting.label, icon = waiting.icon)
        Text(waiting.body, Modifier.padding(top = Spacing.md, bottom = Spacing.lg), style = LocusType.rowSupporting, maxLines = BODY_LINES, overflow = TextOverflow.Ellipsis)
        val act = waiting.onAction
        if (act == null) {
            MainButton(waiting.action, waiting.onOpen, Modifier.fillMaxWidth())
        } else {
            JoinedButtons(quiet = ButtonSpec(stringResource(R.string.library_action_details), waiting.onOpen), main = ButtonSpec(waiting.action, act))
        }
    }
}

/** Enough for any description that is a description; the review shows every word. */
private const val BODY_LINES = 6
