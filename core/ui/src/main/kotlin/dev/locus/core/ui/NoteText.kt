package dev.locus.core.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextDirection
import dev.locus.core.designsystem.LocusType

/**
 * A note or a task in full, as it was written, to read and select. Each paragraph reads by its own first letter, at the
 * side it starts from, as in a message (docs/design/localization.md, "Right to left and digits").
 */
@Composable
fun NoteText(text: String, modifier: Modifier = Modifier) {
    SelectionContainer {
        Text(text, modifier.fillMaxWidth(), style = LocusType.rowSupporting.copy(textDirection = TextDirection.Content))
    }
}
