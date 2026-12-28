package dev.locus.core.designsystem

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The one channel for short-lived messages: "Saved", "Couldn't save", "Scheduled", "Copied". It
 * replaces Toasts and per-screen SnackbarHosts. Persistent problems that need the user stay in a
 * [Banner]; a screen that couldn't load shows an [ErrorState].
 *
 * Get it with [Locus.feedback] and call [show]. Messages queue and show one at a time in the host's
 * snackbar. An [action] ("Undo", "Open") runs [onAction] in the host's scope, so it still runs if the
 * screen that asked has gone. [onDismiss] runs once when the message goes away without its action being
 * performed (it timed out, was swiped away, or a later message replaced it). It doesn't run when the host is
 * cancelled (the activity recreated on rotation), so a deferred change, such as a delete that "Undo" can still
 * take back, must not depend on it alone: the owner (a ViewModel) keeps its own timer, and [onDismiss] only
 * commits sooner. A ViewModel doesn't hold this: it exposes an event and the screen shows it.
 *
 * MainActivity hosts it for the whole app ([ProvideLocusFeedback] and [LocusFeedbackHost] at the root),
 * and a screen with a bottom bar (a composer, a key bar) hosts its own inside so its messages sit above
 * that bar. Code outside composition (an Intent helper, a callback) takes the screen's [LocusFeedback]
 * as a parameter, or reports through an event the screen collects.
 *
 * Toasts: only for a message that fires as Locus goes to the background (right after handing off to
 * another app, or from a service), where a snackbar would never be seen; use [toastFeedback] there and
 * say why on the line (`// toast: <reason>`). Without a host, [Locus.feedback] still falls back to a
 * Toast so nothing is lost, but every screen is under one, so that fallback shouldn't fire while Locus is
 * in front. `ToastGuardTest` fails on any other Toast.
 */
@Stable
interface LocusFeedback {
    fun show(
        message: String,
        tone: Tone = Tone.Neutral,
        action: String? = null,
        onAction: (() -> Unit)? = null,
        onDismiss: (() -> Unit)? = null,
    )

    /**
     * The host of the screen in front, for a message from above the screens (the reading bar), which would lie over that
     * screen's bottom bar in the app's own host. Look it up when there is something to show.
     */
    val front: LocusFeedback get() = this
}

/**
 * How long a message stays: long when it has an action (time to reach it) or reports a problem
 * (time to read it), short otherwise.
 */
fun feedbackDuration(tone: Tone, hasAction: Boolean): SnackbarDuration = when {
    hasAction -> SnackbarDuration.Long
    tone == Tone.Critical || tone == Tone.Caution -> SnackbarDuration.Long
    else -> SnackbarDuration.Short
}

/** The icon a message of [tone] leads with. */
internal fun feedbackIcon(tone: Tone): ImageVector = when (tone) {
    Tone.Live -> LocusIcons.Check
    Tone.Caution, Tone.Critical -> LocusIcons.Alert
    Tone.Neutral, Tone.Brand, Tone.Info -> LocusIcons.Info
}

/** A [LocusFeedback] backed by a snackbar host. Create with [rememberLocusFeedbackState]. */
@Stable
class LocusFeedbackState internal constructor(
    internal val hostState: SnackbarHostState,
    private val scope: CoroutineScope,
) : LocusFeedback {
    /** The hosts of the screens under this one, the last opened on top. */
    internal val inner = mutableListOf<LocusFeedbackState>()

    override val front: LocusFeedback get() = inner.lastOrNull()?.front ?: this

    override fun show(message: String, tone: Tone, action: String?, onAction: (() -> Unit)?, onDismiss: (() -> Unit)?) {
        scope.launch {
            val visuals = FeedbackVisuals(message, tone, action, feedbackDuration(tone, action != null))
            // A cancelled host (the activity recreated on rotation) throws here and calls neither.
            when (hostState.showSnackbar(visuals)) {
                SnackbarResult.ActionPerformed -> onAction?.invoke()
                SnackbarResult.Dismissed -> onDismiss?.invoke()
            }
        }
    }
}

@Composable
fun rememberLocusFeedbackState(): LocusFeedbackState {
    val scope = rememberCoroutineScope()
    return remember(scope) { LocusFeedbackState(SnackbarHostState(), scope) }
}

/** Makes [state] the [Locus.feedback] for [content]: once at the app root, and in a screen that has its own host. */
@Composable
fun ProvideLocusFeedback(state: LocusFeedbackState, content: @Composable () -> Unit) {
    val outer = LocalLocusFeedback.current as? LocusFeedbackState
    DisposableEffect(outer, state) {
        outer?.inner?.add(state)
        onDispose { outer?.inner?.remove(state) }
    }
    CompositionLocalProvider(LocalLocusFeedback provides state, content = content)
}

/** Shows [state]'s messages. Put it in the root Scaffold's `snackbarHost` (or a Box at the bottom). */
@Composable
fun LocusFeedbackHost(state: LocusFeedbackState, modifier: Modifier = Modifier) {
    SnackbarHost(state.hostState, modifier) { data -> FeedbackSnackbar(data) }
}

private class FeedbackVisuals(
    override val message: String,
    val tone: Tone,
    override val actionLabel: String?,
    override val duration: SnackbarDuration,
) : SnackbarVisuals {
    override val withDismissAction: Boolean = false
}

@Composable
private fun FeedbackSnackbar(data: SnackbarData) {
    val tone = (data.visuals as? FeedbackVisuals)?.tone ?: Tone.Neutral
    FeedbackCard(
        message = data.visuals.message,
        tone = tone,
        action = data.visuals.actionLabel,
        onAction = data::performAction,
    )
}

/**
 * One message, styled like the app's cards rather than Material's dark bar: a raised surface, a
 * hairline edge, and a small tinted icon that says what kind of message it is.
 */
@Composable
internal fun FeedbackCard(message: String, tone: Tone, action: String?, onAction: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(Radius.control)
    Surface(
        modifier
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm)
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = shape,
        color = Locus.colors.raised,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = FeedbackElevation,
    ) {
        Row(
            Modifier
                .border(Stroke.hairline, Locus.colors.hairline, shape)
                .heightIn(min = Sizes.touchTarget)
                .padding(start = Spacing.md, end = if (action != null) Spacing.xs else Spacing.md, top = Spacing.sm, bottom = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(IconSize.large).background(tone.container(), CircleShape), contentAlignment = Alignment.Center) {
                Icon(feedbackIcon(tone), contentDescription = null, tint = tone.onContainer(), modifier = Modifier.size(IconSize.small))
            }
            Text(
                message,
                Modifier.weight(1f).padding(horizontal = Spacing.md),
                style = LocusType.rowSupporting,
                maxLines = 3,
            )
            if (action != null) {
                TextButton(onClick = onAction, modifier = Modifier.heightIn(min = Sizes.touchTarget)) {
                    Text(action, style = LocusType.label)
                }
            }
        }
    }
}

private val FeedbackElevation = 6.dp

/**
 * A Toast, for a message that fires as Locus goes to the background, where no snackbar would be seen
 * (see [LocusFeedback]). Everything shown while Locus is in front goes through [Locus.feedback] or a
 * screen's [LocusFeedback] passed down; each call here says why on its line (`// toast: <reason>`).
 */
fun toastFeedback(context: Context): LocusFeedback = ToastFeedback(context.applicationContext)

/** Used when no host is provided: a Toast, without the action; [onDismiss] runs right after it (nothing to undo with). */
private class ToastFeedback(private val context: Context) : LocusFeedback {
    override fun show(message: String, tone: Tone, action: String?, onAction: (() -> Unit)?, onDismiss: (() -> Unit)?) {
        val length = if (feedbackDuration(tone, hasAction = false) == SnackbarDuration.Long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
        Toast.makeText(context, message, length).show()
        onDismiss?.invoke()
    }
}

internal val LocalLocusFeedback = staticCompositionLocalOf<LocusFeedback?> { null }

@Composable
internal fun currentFeedback(): LocusFeedback {
    val context = LocalContext.current.applicationContext
    val fallback = remember(context) { ToastFeedback(context) }
    return LocalLocusFeedback.current ?: fallback
}
