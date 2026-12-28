package dev.locus.core.designsystem

import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.KeyInputModifierNode
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalFocusManager

/**
 * For a text field of more than one line that holds prose: a hardware keyboard's Tab goes to the next control, as in a
 * single line. Without it Compose types a tab there, so the keyboard gets no further (Shift+Tab goes back by itself).
 * A prompt is prose too, placeholders and all: a tab typed there by accident changes it, and the buttons under it are out of
 * reach. Only a field for a command or code leaves this out and keeps its tab.
 */
fun Modifier.tabMovesFocus(): Modifier = this then TabMovesFocusElement

private data object TabMovesFocusElement : ModifierNodeElement<TabMovesFocusNode>() {
    override fun create() = TabMovesFocusNode()

    override fun update(node: TabMovesFocusNode) = Unit

    override fun InspectorInfo.inspectableProperties() {
        name = "tabMovesFocus"
    }
}

private class TabMovesFocusNode : Modifier.Node(), KeyInputModifierNode, CompositionLocalConsumerModifierNode {
    override fun onPreKeyEvent(event: KeyEvent): Boolean {
        if (event.key != Key.Tab || event.hasModifier) return false
        if (event.type == KeyEventType.KeyDown) currentValueOf(LocalFocusManager).moveFocus(FocusDirection.Next)
        return true
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = false

    private val KeyEvent.hasModifier: Boolean get() = isShiftPressed || isCtrlPressed || isAltPressed || isMetaPressed
}
