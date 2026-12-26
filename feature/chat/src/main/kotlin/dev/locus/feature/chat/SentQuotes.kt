package dev.locus.feature.chat

import dev.locus.core.designsystem.directedBy
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.inTranscript
import dev.locus.core.model.QuotedPassage

/** What a sent message points at, above its text: the element [picked] in the browser, then the passages it quoted. */
@Composable
internal fun SentPointers(picked: String?, quotes: List<QuotedPassage>) {
    if (picked == null && quotes.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs), horizontalAlignment = Alignment.End) {
        picked?.let { PickedElementChip(it) }
        SentQuotes(quotes)
    }
}

/**
 * The passages a sent or queued message quoted, above its text (docs/design/quote-reply.md), numbered as its words
 * refer to them when there are several. A long one shows its start; a tap shows all of it, and another its start again.
 */
@Composable
internal fun SentQuotes(quotes: List<QuotedPassage>) {
    if (quotes.isEmpty()) return
    Column(Modifier.widthIn(max = Sizes.readable), verticalArrangement = Arrangement.spacedBy(Spacing.xs), horizontalAlignment = Alignment.End) {
        quotes.forEachIndexed { i, q -> SentQuote(q, number = (i + 1).takeIf { quotes.size > 1 }) }
    }
}

@Composable
private fun SentQuote(passage: QuotedPassage, number: Int?) {
    val resources = LocalResources.current
    val shown = remember(passage, resources) { quoteShown(resources, passage) }
    val long = shown.length > SHORT_CHARS || shown.lines().size > SHORT_LINES
    var open by rememberSaveable(passage.text) { mutableStateOf(false) }
    val toggle = if (!long) {
        Modifier
    } else {
        Modifier.clickable(role = Role.Button, onClickLabel = stringResource(if (open) R.string.chat_quote_show_less else R.string.chat_quote_show_all)) { open = !open }
    }
    Row(
        Modifier.clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill))
            .then(toggle)
            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
    ) {
        Icon(LocusIcons.Quote, contentDescription = null, modifier = Modifier.padding(top = Spacing.xxs).size(IconSize.small), tint = MaterialTheme.colorScheme.primary)
        Text(
            number?.let { stringResource(R.string.chat_quote_numbered, it, shown) } ?: shown,
            Modifier.padding(start = Spacing.sm),
            style = LocusType.rowSupporting.directedBy(shown).inTranscript(),
            maxLines = if (open || !long) Int.MAX_VALUE else SHORT_LINES,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A quote longer than this many characters or lines shows its start until tapped. */
private const val SHORT_CHARS = 240
private const val SHORT_LINES = 3
