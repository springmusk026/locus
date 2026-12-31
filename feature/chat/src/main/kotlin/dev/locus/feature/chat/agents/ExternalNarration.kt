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

/** The folded steps card's line: the latest narration, two lines, its `code` shown as code, without the marks of bold words. */
@Composable
internal fun NarrationPreview(text: String) {
    SupportingText(
        codeSpans(withoutBoldMarks(text.trim())),
        Modifier.padding(start = Spacing.md, end = Spacing.md, bottom = Spacing.sm),
        maxLines = 2,
    )
}

/** "**Hono** is fastest" as "Hono is fastest". Only marks around words: `**kwargs`, `2 ** 3`, paths with stars and code stay as they are. */
internal fun withoutBoldMarks(text: String): String =
    text.split('`').mapIndexed { i, part -> if (i % 2 == 0) BOLD.replace(part, "$1") else part }.joinToString("`")

private val BOLD = Regex("""(?<![\w*/])\*\*([^\s*/](?:[^*\n]*[^\s*/])?)\*\*(?![\w*/])""")
