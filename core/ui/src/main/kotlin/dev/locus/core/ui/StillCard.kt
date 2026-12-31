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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest

/**
 * Whether a card that asks for an answer has stood in its place long enough to be answered: half a second from when it comes
 * in, and from when it last went somewhere else (docs/design/approvals-waiting.md, "A card stands still first"). Until then its
 * answers look as always and do nothing, whether tapped, pressed on a keyboard or chosen in a screen reader.
 *
 * Kept by [rememberStillCard]. The card has [standsStill], its answers [pressedOnceStill] and [answer]. [far] is a move that
 * counts, at once or in small steps.
 */
@Stable
class StillCard internal constructor(private val far: Int) {
    private val moves = MutableStateFlow(0)
    private var top = UNPLACED
    private var bottom = UNPLACED

    /** How far it went since it last stood somewhere. */
    private var gone = 0

    internal var waits = true
        private set

    /** Runs [send] if the card stands still. */
    fun answer(send: () -> Unit) {
        if (!waits) send()
    }

    /** Starts the wait again. */
    internal fun restart() {
        gone = 0
        waits = true
        moves.value++
    }

    /** A card that grows or shrinks keeps one edge; only one that went somewhere else moves both. */
    internal fun placed(newTop: Int, newBottom: Int) {
        if (top != UNPLACED) gone += listOf(newTop - top, newBottom - bottom).minBy(::abs)
        top = newTop
        bottom = newBottom
        if (abs(gone) >= far) restart()
    }

    internal suspend fun wait(): Nothing = moves.collectLatest {
        delay(STILL_FOR)
        waits = false
    }

    private companion object {
        const val UNPLACED = Int.MIN_VALUE
    }
}

/** The state of the card that asks [id]; another one starts its own wait. */
@Composable
fun rememberStillCard(id: Any): StillCard {
    // Less than it takes to bring another card's button under a finger that hasn't moved.
    val far = with(LocalDensity.current) { Sizes.touchTarget.roundToPx() / 2 }
    val card = remember(id, far) { StillCard(far) }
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
