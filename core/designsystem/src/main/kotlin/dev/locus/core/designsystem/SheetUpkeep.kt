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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/*
 * What Material's sheet (1.5) leaves to its caller, for every sheet at once: when it has really closed, and that it
 * can be used again after it was pulled about. Tests: SheetDragTest.
 */

/** Where a sheet stands, and with which page in it: when one of these changes it isn't at rest yet. */
private data class Standing(val offset: Float, val height: Int, val page: Any)

/**
 * Looks at where the sheet has come to rest, with no finger on it, and puts right what doesn't fit:
 *
 * - Hidden: tells the caller it has closed, however it got there, also when it never opened all the way. Material's own
 *   onDismissRequest isn't used for this: it also fires for a sheet caught under the finger in the lower half, and
 *   after a swipe it is the one the sheet opened with.
 * - Hidden, but it may not be (work in progress, unsaved text; its height changed at the wrong moment), or closing it
 *   led to another page ([SheetPages]): it comes back. Out of sight, its window would still take every tap.
 * - In view, but Material believes it is still moving, after its height changed under a finger: it would take every
 *   tap in it for a catch, so its buttons do nothing. Showing it where it already is ends that.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SheetUpkeep(state: SheetState, closing: SheetClosing, track: SheetTrack, onDismiss: () -> Unit) {
    val dismiss by rememberUpdatedState(onDismiss)
    // Its own scope: showing the sheet moves it, which ends the wait it was called from.
    val showing = rememberCoroutineScope()
    LaunchedEffect(state, closing, track) {
        snapshotFlow { state.targetValue }.first { it != SheetValue.Hidden } // before it opens there is nothing to look at
        var told: Any? = null // the page whose caller knows that it has closed
        snapshotFlow {
            if (track.held || !state.isAstray()) null else Standing(state.requireOffset(), track.height, closing.page)
        }.collectLatest { standing ->
            if (standing == null) told = null
            while (standing != null) {
                state.awaitRest()
                val hidden = state.isHidden()
                when {
                    closing.leaving || hidden && told == standing.page -> return@collectLatest
                    hidden && told == null && closing.mayChangeTo(SheetValue.Hidden) -> {
                        told = standing.page
                        closing.request(dismiss)
                        return@collectLatest
                    }
                }
                told = null
                showing.launch { state.show() }.join() // a drag may end it: then look again
            }
        }
    }
}

/** On its way out, moving, or hidden: all of them pass, unless the sheet has come to rest like that. */
@OptIn(ExperimentalMaterial3Api::class)
private fun SheetState.isAstray(): Boolean = isAnimationRunning || targetValue == SheetValue.Hidden

/** Hidden, and not about to open: a sheet on its way in hasn't settled in view yet either. */
@OptIn(ExperimentalMaterial3Api::class)
private fun SheetState.isHidden(): Boolean = targetValue == SheetValue.Hidden && (currentValue == SheetValue.Hidden || !isVisible)

/** In frames, not time: on a stalled phone a sheet in the middle of a move would look at rest. */
@OptIn(ExperimentalMaterial3Api::class)
private suspend fun SheetState.awaitRest() = repeat(if (isAnimationRunning) STUCK_FRAMES else REST_FRAMES) { withFrameNanos {} }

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

/** A sheet let go starts to move within this many frames, so by then it is at rest. */
private const val REST_FRAMES = 3

/** Longer, since the movement it is said to be in may only just have begun. */
private const val STUCK_FRAMES = 6
