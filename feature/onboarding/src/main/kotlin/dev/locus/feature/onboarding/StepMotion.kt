package dev.locus.feature.onboarding

import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.runtime.Composable
import dev.locus.core.designsystem.rememberPredictivePages

/**
 * Steps move like pages (docs/design/design-system.md, "Page motion"). The back gesture seeks to the step
 * before, so it peeks in under the finger, and [onBack] runs when it's let go; on the first step back is
 * the app's (Nav3) to take.
 */
@Composable
internal fun rememberStepTransition(step: Step, onBack: () -> Unit): SeekableTransitionState<Step> =
    rememberPredictivePages(step, Step.entries.getOrNull(step.ordinal - 1), onBack = onBack)
