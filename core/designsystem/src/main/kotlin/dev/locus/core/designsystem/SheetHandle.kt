package dev.locus.core.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.launch

/**
 * A [LocusSheet]'s drag handle, drawn as Material's (a 32×4dp bar) in a [Sizes.touchTarget] square. It takes
 * the place of Material's, which is 32dp wide and sits in two nodes of the same size that TalkBack reads twice.
 * This is one stop: "Drag handle", a tap that closes the sheet, and Close in TalkBack's actions. A LocusSheet
 * never stops part-way open (skipPartiallyExpanded), so there is no Expand.
 * Closing goes through [closing], as Back and a swipe do: "Discard your changes?" first while the sheet holds
 * unsaved text. While the sheet may not close at all, the handle only draws: there is nothing to do with it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SheetHandle(state: SheetState, closing: SheetClosing, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val label = stringResource(R.string.designsystem_sheet_handle)
    val closeLabel = stringResource(R.string.common_close)
    val close: () -> Unit = {
        if (closing.mayChangeTo(SheetValue.Hidden)) {
            scope.launch { state.hide() }.invokeOnCompletion { if (!state.isVisible) onDismiss() }
        }
    }
    val handle = if (closing.mayClose) Modifier.clickable(onClickLabel = closeLabel, onClick = close) else null
    Box(
        Modifier.fillMaxWidth().wrapContentWidth().size(Sizes.touchTarget).then(
            handle?.semantics {
                contentDescription = label
                dismiss(closeLabel) { close(); true }
            } ?: Modifier.clearAndSetSemantics {},
        ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(width = Sizes.sheetHandleWidth, height = Sizes.sheetHandleThickness)
                .background(MaterialTheme.colorScheme.onSurfaceVariant, Radius.pill),
        )
    }
}
