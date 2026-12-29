package dev.locus.core.designsystem

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.dropWhile

/*
 * What Material's sheet (1.5) leaves to its caller, for every sheet at once: when it has really closed, and that it
 * can be used again after it was pulled about. Tests: SheetDragTest.
 */

/**
 * Tells the caller that the sheet has closed: once it has come to rest hidden, however it got there. Material's own
 * onDismissRequest isn't used for this. It also fires for a sheet caught under the finger in the lower half, and after
 * a swipe it is the one the sheet opened with.
 *
 * A sheet that may not be hidden (work in progress, unsaved text) but was, since its height changed at the wrong
 * moment, comes back: out of sight its window would still take every tap.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ClosesWhenHidden(state: SheetState, closing: SheetClosing, onDismiss: () -> Unit) {
    val dismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(state, closing) {
        snapshotFlow { state.currentValue }.dropWhile { it == SheetValue.Hidden }.collect { value ->
            if (value != SheetValue.Hidden) return@collect
            if (closing.mayChangeTo(SheetValue.Hidden)) closing.request(dismiss) else state.show()
        }
    }
}

/**
 * Ends a movement that Material believes is still going on. When the height changes while a finger holds the sheet
 * (a list loads, a line is added), the sheet stays "moving" after it has settled, and takes every tap in it for a
 * catch: its buttons do nothing. Showing it where it already is ends that.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EndsStuckMovement(state: SheetState, held: State<Boolean>) {
    LaunchedEffect(state) {
        snapshotFlow {
            val moving = state.isAnimationRunning && state.currentValue != SheetValue.Hidden && !held.value
            if (moving) state.requireOffset() else null
        }.collectLatest { offset ->
            if (offset == null) return@collectLatest
            delay(AT_REST_MS) // a sheet that does move has another offset by then, which starts this again
            state.show()
        }
    }
}

/** Keeps [held] true while a finger is on the sheet. In the first pass, so it is over before the release is acted on. */
internal fun Modifier.notesTouch(held: MutableState<Boolean>): Modifier = pointerInput(held) {
    awaitPointerEventScope {
        while (true) held.value = awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }
    }
}

/** Material lets a released sheet slide even with "Remove animations", unless its theme has no motion. */
@Composable
internal fun SheetMotion(content: @Composable () -> Unit) {
    MaterialTheme(motionScheme = if (rememberReduceMotion()) NoMotion else MaterialTheme.motionScheme, content = content)
}

private object NoMotion : MotionScheme {
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> fastSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> slowSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> slowEffectsSpec(): FiniteAnimationSpec<T> = snap()
}

private const val AT_REST_MS = 100L
