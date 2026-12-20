package dev.locus.core.designsystem

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Whether Locus is the app in front: the top resumed activity (`Activity.onTopResumedActivityChanged`, Android 10+).
 * In split screen, a freeform or desktop window, or with another app's activity over it, Locus can stay on screen
 * and resumed while another app is the one in front; what holds the microphone lets go then
 * (docs/design/adaptive-ready-tier3.md, T-Multi-Window_Resources). The window's own focus is not the signal:
 * Locus's own sheets and dialogs are windows of their own, and take it while Locus is still in front.
 */
@Stable
class AppInFront(inFront: Boolean) {
    var inFront by mutableStateOf(inFront)
}

/** The activity's [AppInFront]. Without one (previews, screenshots, tests) Locus is in front. */
@Suppress("CompositionLocalAllowlist") // Set once by MainActivity, read by voice mode; a parameter would cross every screen down to it.
val LocalAppInFront = staticCompositionLocalOf { AppInFront(true) }
