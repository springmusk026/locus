package dev.locus.core.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.Tone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

/**
 * Whether everything a card asks has been in view: a yes counts only then (docs/design/approvals-waiting.md, "What the card
 * says"). Kept by [rememberAskedInView], filled by [ApprovalFrame].
 */
@Stable
class AskedInView internal constructor(private val scope: CoroutineScope, pinned: Boolean) {
    internal val scroll = ScrollState(0)
    internal var height by mutableIntStateOf(0)

    /** The end of what is asked has been on screen; stays true once it has. */
    internal var read by mutableStateOf(false)

    /** The answers stand under every word, so whoever reaches them went past it all. */
    internal var above by mutableStateOf(!pinned)

    val whole: Boolean get() = above || read
    internal val laidOut: Boolean get() = height > 0 && scroll.viewportSize > 0
    internal val atEnd: Boolean get() = laidOut && scroll.value + scroll.viewportSize >= height

    /** The next part of what is asked. */
    fun showMore() {
        scope.launch { scroll.animateScrollBy(scroll.viewportSize * PAGE) }
    }

    private companion object {
        /** A page keeps its last lines in view, so nobody loses their place. */
        const val PAGE = 0.8f
    }
}

/** The state of the request named [id]: another one starts at its first line, unseen. [pinned] as [ApprovalFrame]'s. */
@Composable
fun rememberAskedInView(id: Any, pinned: Boolean): AskedInView {
    val scope = rememberCoroutineScope()
    val inView = remember(id, pinned) { AskedInView(scope, pinned) }
    LaunchedEffect(inView) {
        if (!pinned) return@LaunchedEffect
        snapshotFlow { inView.laidOut }.first { it }
        val scrolled = !inView.atEnd
        snapshotFlow { inView.atEnd }.first { it }
        // The button that scrolled here becomes Allow: not under a finger that is still tapping.
        if (scrolled) delay(SETTLE)
        inView.read = true
    }
    return inView
}

/**
 * The surface of every request (Locus's own approval, a coding agent's, voice mode's): [asked], [details] once they are
 * open, then the [answers].
 *
 * [pinned] is for a place of limited height (the chat's dock, the browser's): what is asked and Details scroll, each in its
 * own part, and the answers stay in view under them, with the keyboard open too. A yes to words nobody has seen is not
 * possible there: until the end of [asked] has been in view, [AskedInView.whole] is false and the answers offer to show the
 * rest instead. Where even the answers have no room (a phone on its side with its keyboard), the card scrolls as one.
 */
@Composable
fun ApprovalFrame(
    inView: AskedInView,
    modifier: Modifier = Modifier,
    tone: Tone = Tone.Caution,
    pinned: Boolean = false,
    index: Int = 0,
    count: Int = 1,
    details: (@Composable ColumnScope.() -> Unit)? = null,
    asked: @Composable ColumnScope.() -> Unit,
    answers: @Composable ColumnScope.() -> Unit,
) {
    val whole: @Composable ColumnScope.() -> Unit = {
        asked()
        details?.invoke(this)
        answers()
    }
    if (!pinned) {
        StateSurface(tone, modifier, index, count, content = whole)
        return
    }
    BoxWithConstraints(modifier) {
        val tight = maxHeight < PinnedMin
        SideEffect { inView.above = tight }
        if (tight) {
            Column(Modifier.verticalScroll(rememberScrollState())) { StateSurface(tone, index = index, count = count, content = whole) }
        } else {
            StateSurface(tone, index = index, count = count) {
                AskedOverDetails(
                    Modifier.weight(1f, fill = false),
                    asked = {
                        Box(Modifier.verticalScroll(inView.scroll)) { Column(Modifier.fillMaxWidth().onSizeChanged { inView.height = it.height }, content = asked) }
                    },
                    details = details?.let { more -> { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), content = more) } },
                )
                answers()
            }
        }
    }
}

/** [details] get what [asked] leaves, and at least a third of the height; both are only as tall as they need. */
@Composable
private fun AskedOverDetails(modifier: Modifier, asked: @Composable () -> Unit, details: (@Composable () -> Unit)?) {
    Layout(contents = listOf(asked, details ?: {}), modifier = modifier) { (askedPart, detailsPart), constraints ->
        val loose = constraints.copy(minHeight = 0)
        val more = detailsPart.firstOrNull()
        val first = askedPart.first().measure(if (more == null) loose else loose.copy(maxHeight = loose.maxHeight - loose.maxHeight / DETAILS_PART))
        val second = more?.measure(loose.copy(maxHeight = loose.maxHeight - first.height))
        layout(first.width, first.height + (second?.height ?: 0)) {
            first.placeRelative(0, 0)
            second?.placeRelative(0, first.height)
        }
    }
}

private const val DETAILS_PART = 3
private val SETTLE = 500.milliseconds

/** The answers with a line or two of what they answer. */
private val PinnedMin = Sizes.touchTarget * 5
