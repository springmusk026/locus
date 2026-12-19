package dev.locus.core.designsystem

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Predictive back for the pages inside one screen (docs/design/design-system.md, "Page motion"): the
 * returned state follows [page], and while [previous] (the page back leads to) is set, the back gesture
 * seeks it towards [previous], so that page peeks in under the finger. Letting go calls [onBack], which
 * should make [previous] the [page]; cancelling settles back. With [previous] null the handler is off, so
 * the app's own (Nav3) predictive pop takes the gesture. With reduced motion there is no peek: letting go
 * still calls [onBack], cancelling leaves things as they were.
 */
@Composable
fun <T : Any> rememberPredictivePages(page: T, previous: T?, onBack: () -> Unit): SeekableTransitionState<T> {
    val transition = remember { SeekableTransitionState(page) }
    LaunchedEffect(page) { transition.animateTo(page) }
    val scope = rememberCoroutineScope()
    val reduceMotion = rememberReduceMotion()
    PredictiveBackHandler(enabled = previous != null) { progress ->
        val to = previous ?: return@PredictiveBackHandler
        var seeked = false
        try {
            progress.collect { event ->
                peekFraction(event.progress, reduceMotion)?.let {
                    seeked = true
                    transition.seekTo(it, to)
                }
            }
            onBack()
        } catch (e: CancellationException) {
            if (seeked) scope.launch { transition.animateTo(page) }
            throw e
        }
    }
    return transition
}

/**
 * How far the back gesture's [progress] seeks towards the page underneath, or null for no peek (with
 * [reduceMotion], where the page only changes once the gesture is let go).
 */
fun peekFraction(progress: Float, reduceMotion: Boolean): Float? = if (reduceMotion) null else progress.coerceIn(0f, 1f)

/**
 * The pages of [pages] in an `AnimatedContent`, moving by [depth] ([PageMotion.byDepth]). [content] gets
 * each page and the state to show it with ([PageSnapshots.shown]): [live] for [current], [under] (or its
 * last snapshot) for [previous], the page back peeks at, and for any other page (one animating out) the
 * state it was last shown with. Null means there's nothing to show yet: show it loading.
 */
@Composable
fun <T : Any, S : Any> PredictivePages(
    pages: SeekableTransitionState<T>,
    current: T,
    live: S,
    depth: (T) -> Int,
    modifier: Modifier = Modifier,
    previous: T? = null,
    under: S? = null,
    label: String = "pages",
    content: @Composable (page: T, shown: S?) -> Unit,
) {
    val snapshots = remember { PageSnapshots<T, S>() }
    SideEffect { snapshots.record(current, live) }
    rememberTransition(pages, label = label).AnimatedContent(
        modifier,
        transitionSpec = { PageMotion.byDepth(depth(initialState), depth(targetState)) },
    ) { page ->
        content(page, snapshots.shown(page, current, live, previous, under))
    }
}

/**
 * The state each page was last shown with, so a page animating out (or peeking in) shows what it showed
 * rather than the state of the page that replaced it. Keeps the last [size] pages. Not thread-safe: the
 * UI thread's.
 */
class PageSnapshots<T : Any, S : Any>(private val size: Int = DEFAULT_SIZE) {
    private val last = LinkedHashMap<T, S>()

    /** [page] is showing [state]. */
    fun record(page: T, state: S) {
        last.remove(page)
        last[page] = state
        while (last.size > size) last.remove(last.keys.first())
    }

    /** What [page] shows: [live] when it's [current], [under] (or its snapshot) when it's [previous], else its snapshot. */
    fun shown(page: T, current: T, live: S, previous: T?, under: S?): S? = when (page) {
        current -> live
        previous -> under ?: last[page]
        else -> last[page]
    }

    private companion object {
        const val DEFAULT_SIZE = 8
    }
}
