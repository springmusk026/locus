package dev.locus

import android.graphics.drawable.ColorDrawable
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.AppearanceSettings
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [LocusTheme] with the user's Settings → Appearance, following every change without a restart. [appearance] is held
 * for the whole process ([dev.locus.core.data.repository.SettingsRepository.appearance]), so an activity recreated by
 * a rotation, a resize or a locale change draws its first frame in the right theme. Only at a cold start, before the
 * store has been read, nothing is drawn for at most [FIRST_READ_WAIT_MS], so a dark Locus on a light phone doesn't open
 * with a light frame; a slower read draws the defaults until the stored appearance arrives. With a [copy] of the theme
 * from the last run ([StartTheme]) nothing waits: the copy is drawn until the store has been read.
 *
 * [edgeToEdge]: the activity draws behind the system bars (MainActivity), so their icons and the window's
 * own background follow Locus's theme rather than the phone's. The translucent sheets over other apps
 * leave the bars to their sheet ([dev.locus.core.designsystem.LocusSheet] sets its window's bar icons).
 */
@Composable
internal fun ComponentActivity.AppTheme(appearance: StateFlow<AppearanceSettings?>, edgeToEdge: Boolean, copy: AppearanceSettings? = null, content: @Composable () -> Unit) {
    val current by appearance.collectAsStateWithLifecycle()
    var waitedLongEnough by remember { mutableStateOf(false) }
    if (current == null && copy == null) {
        LaunchedEffect(appearance) {
            withTimeoutOrNull(FIRST_READ_WAIT_MS) { appearance.first { it != null } }
            waitedLongEnough = true
        }
    }
    val shown = current ?: copy ?: AppearanceSettings().takeIf { waitedLongEnough } ?: return
    LocusTheme(shown) {
        if (edgeToEdge) WindowFollowsTheme(this)
        content()
    }
}

/** How long a cold start waits for the stored appearance before drawing the defaults. */
private const val FIRST_READ_WAIT_MS = 150L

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
