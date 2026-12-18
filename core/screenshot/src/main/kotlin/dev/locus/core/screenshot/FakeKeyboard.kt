package dev.locus.core.screenshot

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * A soft keyboard [height] tall, open over the screen: Robolectric has no keyboard, so this hands the window's
 * view an IME inset as Android does when one opens. Compose reads it as it reads a real one (`WindowInsets.ime`,
 * `imePadding`), so only where the keyboard's height comes from differs from the app. Put it anywhere in the content.
 */
@Composable
fun FakeKeyboard(height: Dp) {
    val view = LocalView.current
    val bottom = with(LocalDensity.current) { height.roundToPx() }
    LaunchedEffect(view, bottom) {
        // After the frames that set up Compose's inset listener and answered its first request for insets.
        repeat(2) { withFrameNanos {} }
        val ime = WindowInsetsCompat.Type.ime()
        val insets = WindowInsetsCompat.Builder().setInsets(ime, Insets.of(0, 0, 0, bottom)).setVisible(ime, true).build()
        ViewCompat.dispatchApplyWindowInsets(view, insets)
    }
}
