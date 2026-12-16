package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.codeSpans
import dev.locus.feature.chat.ThoughtMarkdown

/**
 * The agent's narration between its steps, as it wrote it: Markdown in the normal chat's quiet reasoning style
 * ([ThoughtMarkdown]), selectable, every character kept (`__init__`, `**kwargs`). Longer narration is a reply ([isNote]).
 */
@Composable
internal fun NarrationNote(text: String) {
    Box(Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.sm)) { ThoughtMarkdown(text.trim()) }
}

/** The folded steps card's line: the latest narration, two lines, its `code` shown as code and nothing removed. */
@Composable
internal fun NarrationPreview(text: String) {
    SupportingText(
        codeSpans(text.trim()),
        Modifier.padding(start = Spacing.md, end = Spacing.md, bottom = Spacing.sm),
        maxLines = 2,
    )
}
