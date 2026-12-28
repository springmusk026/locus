package dev.locus.feature.chat

import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.directedBy
import android.content.res.Resources
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import dev.locus.core.agent.QuotedReplies
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Stroke
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.model.QuotedPassage
import kotlinx.coroutines.delay

/**
 * The quotes waiting above the text box (docs/design/quote-reply.md), in a Locus chat's composer and a coding agent's:
 * a card each, in a list that scrolls within [quoteListMaxHeight], so the box stays on screen however many there are.
 * A card opens [QuoteSheet]. A new quote brings up the box and the keyboard, and TalkBack hears "Quote added".
 */
@Composable
internal fun ComposerQuoteCards(quotes: ComposerQuotes?, focus: FocusRequester) {
    Column {
        QuoteAddedEffects(quotes?.handler, focus)
        if (!quotes?.quotes.isNullOrEmpty()) QuoteCardList(quotes)
    }
}

/** [ComposerQuoteCards]'s list, and the sheet of the card that's open. */
@Composable
private fun QuoteCardList(quotes: ComposerQuotes) {
    val list = quotes.quotes
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    Column(
        Modifier.padding(start = Spacing.md, end = Spacing.md, top = Spacing.md).heightIn(max = quoteListMaxHeight()).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        list.forEachIndexed { i, q ->
            QuoteCard(q, number = (i + 1).takeIf { list.size > 1 }, onOpen = { open = q.id }, onRemove = { quotes.actions.remove(q.id) })
        }
    }
    SheetFor(list.firstOrNull { it.id == open }) { q ->
        QuoteSheet(
            q,
            onDone = { comment -> quotes.actions.setComment(q.id, comment); open = null },
            onRemove = { quotes.actions.remove(q.id); open = null },
            onDismiss = { open = null },
        )
    }
}

/** One waiting quote: the quote mark, two lines of the passage, the comment, "Shortened", and Remove. Tap opens it. */
@Composable
internal fun QuoteCard(passage: QuotedPassage, number: Int?, onOpen: () -> Unit, onRemove: () -> Unit) {
    val resources = LocalResources.current
    val shown = remember(passage, resources) { quoteShown(resources, passage) }
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClickLabel = stringResource(R.string.chat_quote_open), onClick = onOpen)
            .padding(start = Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(LocusIcons.Quote, contentDescription = null, modifier = Modifier.size(IconSize.small), tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f).padding(start = Spacing.sm, top = Spacing.sm, bottom = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
            Text(
                number?.let { stringResource(R.string.chat_quote_numbered, it, shown) } ?: shown,
                style = LocusType.rowSupporting.directedBy(shown),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            passage.comment.takeIf { it.isNotBlank() }?.let { Text(it, style = LocusType.supporting.directedBy(it), color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            if (passage.omittedChars > 0) SupportingText(stringResource(R.string.chat_quote_shortened), style = LocusType.supporting, maxLines = 1)
        }
        BarButton(LocusIcons.Close, stringResource(R.string.chat_quote_remove, shown.take(REMOVE_NAME_CHARS)), onClick = onRemove)
    }
}

/**
 * The whole of a waiting quote: the passage (a long one scrolls in its box), how much a shortened one left out, and a field
 * for a comment on it alone, kept through a rotation; Done keeps the comment, Remove takes the quote off.
 */
@Composable
internal fun QuoteSheet(passage: QuotedPassage, onDone: (String) -> Unit, onRemove: () -> Unit, onDismiss: () -> Unit) {
    var comment by rememberSaveable(passage.id) { mutableStateOf(passage.comment) }
    val resources = LocalResources.current
    dev.locus.core.designsystem.LocusSheet(
        title = stringResource(R.string.chat_quote_sheet_title),
        onDismiss = onDismiss,
        action = stringResource(R.string.chat_quote_done),
        onAction = { onDone(comment) },
        unsavedChanges = comment.trim() != passage.comment,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            Row(
                Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill))
                    // A long passage scrolls in its own box, so the comment field under it stays in reach.
                    .heightIn(max = Sizes.inlineScroll).verticalScroll(rememberScrollState()).padding(Spacing.md),
            ) {
                Icon(LocusIcons.Quote, contentDescription = null, modifier = Modifier.size(IconSize.small), tint = MaterialTheme.colorScheme.primary)
                androidx.compose.foundation.text.selection.SelectionContainer(Modifier.padding(start = Spacing.sm)) {
                    Text(remember(passage, resources) { quoteShown(resources, passage) }, style = LocusType.body)
                }
            }
            if (passage.omittedChars > 0) {
                SupportingText(stringResource(R.string.chat_quote_shortened_counts, count(resources, passage.omittedChars), count(resources, QuotedReplies.MAX_CHARS)))
            }
            dev.locus.core.designsystem.LocusCard {
                dev.locus.core.designsystem.TextArea(comment, { comment = it }, placeholder = stringResource(R.string.chat_quote_comment_placeholder))
            }
            dev.locus.core.designsystem.ActionRow(contentPadding = androidx.compose.foundation.layout.PaddingValues()) {
                androidx.compose.material3.TextButton(onClick = onRemove) { Text(stringResource(R.string.chat_quote_remove_button)) }
            }
        }
    }
}

/** Quote reply at the top of a reply's More menu. */
@Composable
internal fun QuoteReplyMenuItem(onClick: () -> Unit) {
    androidx.compose.material3.DropdownMenuItem(
        text = { Text(stringResource(R.string.chat_quote_reply)) },
        leadingIcon = { Icon(LocusIcons.Quote, null) },
        onClick = onClick,
    )
}

/**
 * Each new quote this screen added ([QuoteHandler.added]): the box gets the cursor and the keyboard comes up, and a
 * polite live region says "Quote added" (two nodes taking turns, so a second one is read too, as [ChatStatusRegion]).
 */
@Composable
private fun QuoteAddedEffects(handler: QuoteHandler?, focus: FocusRequester) {
    val added = handler?.added ?: 0
    val keyboard = LocalSoftwareKeyboardController.current
    var seen by remember(handler) { mutableIntStateOf(added) }
    var said by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(added) {
        if (added <= seen) return@LaunchedEffect
        seen = added
        runCatching { focus.requestFocus() }
        keyboard?.show()
        said = added
        delay(STATUS_CLEAR_MS)
        said = null
    }
    val words = stringResource(R.string.chat_quote_added)
    Row {
        repeat(2) { slot ->
            Box(
                Modifier.size(Stroke.regular).semantics {
                    liveRegion = LiveRegionMode.Polite
                    if (said?.rem(2) == slot) contentDescription = words
                },
            )
        }
    }
}

/**
 * The tallest the quotes get above the box before they scroll: a quarter of the window above the keyboard, at most
 * [Sizes.inlineScroll], so the box and its controls keep their room at any font size and with the keyboard up.
 */
@Composable
private fun quoteListMaxHeight(): Dp {
    val density = LocalDensity.current
    val window = LocalWindowInfo.current.containerSize.height
    val keyboard = WindowInsets.ime.getBottom(density)
    val share = with(density) { ((window - keyboard).coerceAtLeast(0) * LIST_SHARE).toDp() }
    return minOf(Sizes.inlineScroll, share)
}

/** [passage]'s text as shown: the line a shortened one holds where text was left out, in the user's language. */
internal fun quoteShown(resources: Resources, passage: QuotedPassage): String {
    if (passage.omittedChars <= 0) return passage.text
    return passage.text.replaceFirst(
        QuotedReplies.omission(passage.omittedChars),
        resources.getString(R.string.chat_quote_omitted_line, count(resources, passage.omittedChars)),
    )
}

/** [n] in the user's way of writing numbers ("4,000", "4.000"). */
private fun count(resources: Resources, n: Int): String = java.text.NumberFormat.getIntegerInstance(resources.configuration.locales[0]).format(n)

/** How much of the passage a card's Remove names. */
private const val REMOVE_NAME_CHARS = 60

private const val LIST_SHARE = 0.25f
