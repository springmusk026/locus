package dev.locus.feature.library

import dev.locus.core.designsystem.JoinedList
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.JoinedPiece
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.Radius
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.fill
import dev.locus.core.designsystem.windowIsShort

// What Library's five kinds are made of: what waits for the user, a row, a notice.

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
private fun WaitingSurface(waiting: Waiting, index: Int, count: Int, modifier: Modifier) {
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

/** Something Locus tried that didn't work: what and why, with Try again when it can be, and [extra] for a link that helps. */
@Composable
internal fun ProblemSurface(title: String, message: String, onDismiss: () -> Unit, modifier: Modifier = Modifier, onRetry: (() -> Unit)? = null, extra: @Composable ColumnScope.() -> Unit = {}) {
    StateSurface(Tone.Critical, modifier) {
        StateHeader(title, Tone.Critical, icon = LocusIcons.Error)
        Text(message, Modifier.padding(top = Spacing.md), style = LocusType.rowSupporting)
        extra()
        val dismiss = ButtonSpec(stringResource(R.string.library_action_dismiss), onDismiss)
        Column(Modifier.padding(top = Spacing.lg)) {
            if (onRetry == null) MainButton(dismiss.label, onDismiss, Modifier.fillMaxWidth(), tonal = true)
            else JoinedButtons(quiet = dismiss, main = ButtonSpec(stringResource(R.string.library_action_try_again), onRetry))
        }
    }
}

/** Something under way that the user can stop. It stands still: when it waits for them in another app, nothing here moves. */
@Composable
internal fun ProgressRow(title: String, text: String, icon: ImageVector, onCancel: () -> Unit, modifier: Modifier = Modifier) =
    JoinedPiece(0, 1, modifier, color = MaterialTheme.colorScheme.secondaryContainer) {
        ListRow(
            title, subtitle = text, subtitleMaxLines = Int.MAX_VALUE, strong = true,
            leading = { Icon(icon, contentDescription = null) },
            trailing = { TextButton(onClick = onCancel) { Text(stringResource(R.string.library_action_cancel)) } },
        )
    }

/** A line or two the user should read before going on, on its state's colour; [index] and [count] join several of one state. */
@Composable
internal fun Notice(text: String, tone: Tone, modifier: Modifier = Modifier, title: String? = null, index: Int = 0, count: Int = 1, action: (@Composable () -> Unit)? = null) {
    JoinedPiece(index, count, modifier, color = tone.fill()) {
        Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            if (title != null) Text(title, style = LocusType.cardTitle)
            Text(text, style = LocusType.rowSupporting)
            action?.invoke()
        }
    }
}

/** What a sheet's request came back with when it failed, and Try again where that can help. */
@Composable
internal fun SheetFailure(title: String, text: String, onRetry: (() -> Unit)?) = Notice(text, Tone.Critical, title = title) {
    if (onRetry != null) MainButton(stringResource(R.string.library_action_try_again), onRetry, Modifier.fillMaxWidth().padding(top = Spacing.sm))
}

/** In place of a list with nothing in it: what comes here, and how. */
@Composable
internal fun NothingYet(title: String, body: String) = JoinedList { piece { ListRow(title, subtitle = body, subtitleMaxLines = Int.MAX_VALUE, titleMaxLines = 2) } }

/** A row that opens everything about one thing. [note] is what it still needs, [fact] what it's doing or when it changed. */
@Composable
internal fun LibraryRow(title: String, subtitle: String, onClick: () -> Unit, leading: @Composable () -> Unit, modifier: Modifier = Modifier, note: String? = null, fact: String? = null, lines: Int = 3) = ListRow(
    title, modifier, subtitle = subtitle, onClick = onClick, leading = leading, trailing = { RowChevron() },
    titleMaxLines = 2, subtitleMaxLines = lines, strong = true,
    meta = if (note == null && fact == null) null else {
        {
            if (note != null) Text(note, style = LocusType.supporting, color = Locus.colors.onCautionContainer)
            if (fact != null) SupportingText(fact)
        }
    },
)

/** The two answers at the end of a review, after everything there is to read. */
@Composable
internal fun ReviewButtons(onReject: () -> Unit, onApprove: () -> Unit, reject: String = stringResource(R.string.library_action_reject), approveEnabled: Boolean = true, approve: String = stringResource(R.string.library_action_approve)) =
    JoinedButtons(quiet = ButtonSpec(reject, onReject), main = ButtonSpec(approve, onApprove, enabled = approveEnabled), Modifier.padding(top = Spacing.sm))

/** The quiet actions at the end of a thing's sheet; [onRemove] (worded [remove]) comes last, in the critical colour. */
@Composable
internal fun SheetActions(onRemove: () -> Unit, remove: String = stringResource(R.string.library_action_remove), others: @Composable () -> Unit = {}) {
    ActionRow(contentPadding = PaddingValues()) {
        others()
        TextButton(onClick = onRemove) { Text(remove, color = Locus.colors.onCriticalContainer) }
    }
}

/** One kind's page: its list, and [add] always in reach under it (at the list's end in a short window). */
@Composable
internal fun KindPage(modifier: Modifier = Modifier, add: ButtonSpec? = null, content: LazyListScope.() -> Unit) {
    val short = windowIsShort()
    val button = @Composable { place: Modifier -> if (add != null) MainButton(add.label, add.onClick, place.fillMaxWidth(), icon = add.icon ?: LocusIcons.Add, tonal = true) }
    Column(modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = listPadding) {
            content()
            if (short && add != null) item(key = "add") { button(Modifier.padding(top = Spacing.xl)) }
        }
        if (!short) button(Modifier.padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.sm, bottom = Spacing.lg))
    }
}

/** Enough for any description that is a description; the review shows every word. */
private const val BODY_LINES = 6
