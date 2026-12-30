package dev.locus.core.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import dev.locus.core.designsystem.Sizes
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Whether a card that asks for an answer has stood in its place long enough to be answered: half a second from when it comes
 * in, and from every jump after that (docs/design/approvals-waiting.md, "A card stands still first"). Until then its answers
 * look as always and do nothing, whether tapped, pressed on a keyboard or chosen in a screen reader. Moving in small steps, as
 * under a finger that scrolls, it only has to come to rest.
 *
 * Kept by [rememberStillCard]. The card has [standsStill], its answers [pressedOnceStill] and [answer].
 */
@Stable
class StillCard internal constructor(private val jump: Int) {
    private val jumps = MutableStateFlow(0)
    private val steps = MutableStateFlow(0)
    private var top = UNPLACED
    private var bottom = UNPLACED
    private var stayed = false
    private var rests = false

    internal val waits: Boolean get() = !stayed || !rests

    /** Runs [send] if the card stands still. */
    fun answer(send: () -> Unit) {
        if (!waits) send()
    }

    /** Starts the whole wait again. */
    internal fun restart() {
        stayed = false
        jumps.value++
    }

    /** A card that grows or shrinks keeps one edge; only one that went somewhere else moves both. */
    internal fun placed(newTop: Int, newBottom: Int) {
        val moved = top != UNPLACED && newTop != top && newBottom != bottom
        val far = abs(newTop - top) >= jump
        top = newTop
        bottom = newBottom
        if (!moved) return
        rests = false
        steps.value++
        if (far) restart()
    }

    internal suspend fun wait() = coroutineScope {
        launch { jumps.collectLatest { delay(STILL_FOR); stayed = true } }
        launch { steps.collectLatest { delay(REST_FOR); rests = true } }
    }

    private companion object {
        const val UNPLACED = Int.MIN_VALUE
    }
}

/** The state of the card that asks [id]; another one starts its own wait. */
@Composable
fun rememberStillCard(id: Any): StillCard {
    // Far enough to bring another card's button under a finger that hasn't moved.
    val jump = with(LocalDensity.current) { Sizes.touchTarget.roundToPx() / 2 }
    val card = remember(id, jump) { StillCard(jump) }
    LaunchedEffect(card) { card.wait() }
    return card
}

/** On the card itself: follows where it stands. */
fun Modifier.standsStill(card: StillCard): Modifier = onGloballyPositioned { at ->
    val top = at.positionInWindow().y.roundToInt()
    card.placed(top, top + at.size.height)
}

/** On its answers: a press that began before the card stood still never counts, however long it's held. */
fun Modifier.pressedOnceStill(card: StillCard): Modifier = pointerInput(card) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (card.waits) down.consume()
    }
}

/** Longer than the second tap of two takes to come. */
internal val STILL_FOR = 500.milliseconds
private val REST_FOR = 150.milliseconds
