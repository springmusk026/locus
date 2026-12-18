package dev.locus

import android.graphics.drawable.ColorDrawable
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.AppearanceSettings
import kotlinx.coroutines.flow.Flow

/**
 * [LocusTheme] with the user's Settings → Appearance, following every change without a restart. Nothing is
 * drawn until the stored appearance has been read (a few milliseconds at a cold start), so a dark Locus on a
 * light phone doesn't open with a light frame.
 *
 * [edgeToEdge]: the activity draws behind the system bars (MainActivity), so their icons and the window's
 * own background follow Locus's theme rather than the phone's. The translucent sheets over other apps
 * leave the bars to their sheet ([dev.locus.core.designsystem.LocusSheet] sets its window's bar icons).
 */
@Composable
internal fun ComponentActivity.AppTheme(appearance: Flow<AppearanceSettings>, edgeToEdge: Boolean, content: @Composable () -> Unit) {
    val current by appearance.collectAsStateWithLifecycle(initialValue = null)
    val loaded = current ?: return
    LocusTheme(loaded) {
        if (edgeToEdge) WindowFollowsTheme(this)
        content()
    }
}

/** The system bar icons and the window background in Locus's theme, again whenever it turns light or dark. */
@Composable
private fun WindowFollowsTheme(activity: ComponentActivity) {
    val dark = Locus.isDark
    val background = MaterialTheme.colorScheme.background.toArgb()
    DisposableEffect(activity, dark) {
        activity.enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark },
            navigationBarStyle = SystemBarStyle.auto(LIGHT_SCRIM, DARK_SCRIM) { dark },
        )
        onDispose {}
    }
    DisposableEffect(activity, background) {
        activity.window.setBackgroundDrawable(ColorDrawable(background))
        onDispose {}
    }
}

/** The navigation bar scrims `enableEdgeToEdge()` uses by default (three-button navigation only). */
private val LIGHT_SCRIM = android.graphics.Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
private val DARK_SCRIM = android.graphics.Color.argb(0x80, 0x1b, 0x1b, 0x1b)
