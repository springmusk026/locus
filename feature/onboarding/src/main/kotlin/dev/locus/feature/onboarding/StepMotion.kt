package dev.locus.feature.onboarding

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Steps move like pages (docs/design/design-system.md, "Page motion"). The back gesture seeks to the step
 * before, so it peeks in under the finger, and [onBack] runs when it's let go; on the first step back is
 * the app's (Nav3) to take.
 */
@Composable
internal fun rememberStepTransition(step: Step, onBack: () -> Unit): SeekableTransitionState<Step> {
    val transition = remember { SeekableTransitionState(step) }
    LaunchedEffect(step) { transition.animateTo(step) }
    val scope = rememberCoroutineScope()
    val previous = Step.entries.getOrNull(step.ordinal - 1)
    PredictiveBackHandler(enabled = previous != null) { progress ->
        val to = previous ?: return@PredictiveBackHandler
        try {
            progress.collect { transition.seekTo(it.progress, to) }
            onBack()
        } catch (e: CancellationException) {
            scope.launch { transition.animateTo(step) }
            throw e
        }
    }
    return transition
}
