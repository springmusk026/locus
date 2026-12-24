package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import com.mikepenz.markdown.compose.LocalMarkdownAnnotator
import com.mikepenz.markdown.compose.components.MarkdownComponentModel
import dev.locus.core.markdown.LocusTable

/** A Markdown table in a reply ([LocusTable]), whose cells a quote can tell apart; still in a picture ([LocalStillPicture]). [streaming]: a reply being written. */
@Composable
internal fun ChatTable(m: MarkdownComponentModel, streaming: Boolean) {
    // Each cell's text says which row and column it is, so a quote of a selection keeps the rows (QuoteText).
    val annotator = LocalMarkdownAnnotator.current
    val cells = remember(annotator) { QuoteText.cellAnnotator(annotator) }
    CompositionLocalProvider(LocalMarkdownAnnotator provides cells) { LocusTable(m, still = LocalStillPicture.current, streaming = streaming) }
}
