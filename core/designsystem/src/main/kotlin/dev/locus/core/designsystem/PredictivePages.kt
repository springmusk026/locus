package dev.locus.core.designsystem

import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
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
 *
 * [enabled] turns the handler on without a page to peek at, for back that's asked for before the page
 * under it has arrived (Activity right after "View all in this chat"): letting go still calls [onBack].
 * If [page] changes during the gesture (its data arrived), the gesture stops seeking and cancelling
 * leaves the transition with the new page.
 */
@Composable
fun <T : Any> rememberPredictivePages(
    page: T,
    previous: T?,
    enabled: Boolean = previous != null,
    onBack: () -> Unit,
): SeekableTransitionState<T> {
    val transition = remember { SeekableTransitionState(page) }
    LaunchedEffect(page) { transition.animateTo(page) }
    val currentPage by rememberUpdatedState(page)
    val scope = rememberCoroutineScope()
    val reduceMotion = rememberReduceMotion()
    PredictiveBackHandler(enabled = enabled) { progress ->
        val from = currentPage
        val to = previous
        var seeked = false
        try {
            progress.collect { event ->
                val fraction = peekFraction(event.progress, reduceMotion)
                if (to != null && fraction != null && currentPage == from) {
                    seeked = true
                    transition.seekTo(fraction, to)
                }
            }
            onBack()
        } catch (e: CancellationException) {
            if (settlesBack(seeked, transition.targetState, to)) scope.launch { transition.animateTo(currentPage) }
            throw e
        }
    }
    return transition
}

/**
 * Whether a cancelled gesture animates back to the current page: only when it [seeked] and the
 * transition still heads for [to]; a page that changed meanwhile has already animated to itself.
 */
fun <T : Any> settlesBack(seeked: Boolean, target: T, to: T?): Boolean = seeked && to != null && target == to

/**
 * How far the back gesture's [progress] seeks towards the page underneath, or null for no peek (with
 * [reduceMotion], where the page only changes once the gesture is let go).
 */
fun peekFraction(progress: Float, reduceMotion: Boolean): Float? = if (reduceMotion) null else progress.coerceIn(0f, 1f)

/**
 * The pages of [pages] in an `AnimatedContent`, moving by [depth] ([PageMotion.byDepth]). A page under others keeps
 * its saved state (where its list was scrolled to, what was open), so back finds it as it was left; going back to
 * [current] forgets the pages that were over it, so opening one again starts at its top ([PagesUnder]). Pages are
 * told apart by their `toString()`, which a data class, an enum and a string all have.
 */
@Composable
fun <T : Any> PredictivePages(
    pages: SeekableTransitionState<T>,
    current: T,
    depth: (T) -> Int,
    modifier: Modifier = Modifier,
    label: String = "pages",
    content: @Composable (page: T) -> Unit,
) {
    val layout = LocalLayoutDirection.current
    val states = rememberSaveableStateHolder()
    val visited = rememberSaveable(saver = PagesUnder.Saver) { PagesUnder() }
    val at = depth(current)
    LaunchedEffect(current) { visited.arrive(current.toString(), at).forEach(states::removeState) }
    rememberTransition(pages, label = label).AnimatedContent(
        modifier,
        transitionSpec = { PageMotion.byDepth(depth(initialState), depth(targetState), layout) },
    ) { page ->
        states.SaveableStateProvider(page.toString()) { content(page) }
    }
}

/**
 * [PredictivePages] for pages that show one state between them, each its own part of it. [content] gets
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
    /** How many pages' last states are kept; keep it small when a state holds a lot (a file's text). */
    snapshots: Int = PageSnapshots.DEFAULT_SIZE,
    content: @Composable (page: T, shown: S?) -> Unit,
) {
    val kept = remember(snapshots) { PageSnapshots<T, S>(snapshots) }
    SideEffect { kept.record(current, live) }
    PredictivePages(pages, current, depth, modifier, label) { page -> content(page, kept.shown(page, current, live, previous, under)) }
}

/** The pages with saved state and how deep each is: the one showing and those back leads to. */
internal class PagesUnder(private val depths: MutableMap<String, Int> = LinkedHashMap()) {
    /** [page] shows now, at [depth]. Returns the pages that aren't under it, whose state goes. */
    fun arrive(page: String, depth: Int): List<String> {
        val gone = depths.filter { (other, at) -> other != page && at >= depth }.keys.toList()
        gone.forEach(depths::remove)
        depths[page] = depth
        return gone
    }

    companion object {
        val Saver = listSaver<PagesUnder, Any>(
            save = { under -> under.depths.flatMap { (page, depth) -> listOf(page, depth) } },
            restore = { saved -> PagesUnder(saved.chunked(2).associateTo(LinkedHashMap()) { (page, depth) -> page as String to depth as Int }) },
        )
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

    companion object {
        /** Enough for a few pages back and forth. */
        const val DEFAULT_SIZE = 8
    }
}
