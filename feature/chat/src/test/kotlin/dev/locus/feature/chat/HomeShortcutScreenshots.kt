package dev.locus.feature.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.model.Conversation
import dev.locus.core.screenshot.ScreenshotTest
import org.junit.Test

/** "Add to home screen" in a chat row's menu (docs/design/android-bridge.md). */
class HomeShortcutScreenshots : ScreenshotTest() {

    private val row = ConversationRow(Conversation("c1", "Trip to Lisbon", "a", "", 0, 1), running = false, needsApproval = false)

    /**
     * A chat row's menu, drawn on a menu-like surface rather than in its popup (which Robolectric doesn't finish
     * drawing), as the message menu's screenshots are: Pin, Add to home screen, Rename, Lock, Select, Delete.
     */
    @Composable
    private fun Menu(supported: Boolean) {
        val actions = RowActions(
            open = {}, openAt = { _, _ -> }, pin = {}, rename = {}, delete = {}, lockAvailable = true, select = {},
            homeShortcut = HomeShortcut(supported = { supported }, add = { _, _ -> }),
        )
        Box(Modifier.fillMaxSize().padding(Spacing.lg), contentAlignment = Alignment.TopEnd) {
            Surface(shape = MaterialTheme.shapes.extraSmall, color = MaterialTheme.colorScheme.surfaceContainer, shadowElevation = Spacing.xs) {
                Column(Modifier.widthIn(max = Sizes.readable).width(IntrinsicSize.Max).padding(vertical = Spacing.sm)) {
                    ChatRowMenuItems(row, actions, close = {})
                }
            }
        }
    }

    @Test
    fun menu() = snap("chat-row-menu-home-screen", heightDp = 480) { Menu(supported = true) }

    /** A launcher that can't take shortcuts: the entry stays, greyed, with the reason under it. */
    @Test
    fun menuUnsupported() = snap("chat-row-menu-home-screen-unsupported", heightDp = 480) { Menu(supported = false) }
}
