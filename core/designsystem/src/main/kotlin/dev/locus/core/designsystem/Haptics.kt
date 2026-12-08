package dev.locus.core.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback

/**
 * What a haptic means, so every control that means the same thing feels the same
 * (docs/design/design-system.md, "Haptics"). Only Android's standard feedback constants, through Compose's
 * [HapticFeedback]: the platform plays them with `View.performHapticFeedback` and no flags, so they follow
 * the phone's touch-feedback setting and need no permission. No one-shot vibrations.
 */
enum class Haptic {
    /** The user committed to something: Send, Allow, Continue. */
    Confirm,

    /** The user refused or stopped something: Deny, Stop. */
    Reject,

    /** A switch turned on. */
    ToggleOn,

    /** A switch turned off. */
    ToggleOff,

    /** A step in a set of choices: a segmented control moving to another option. */
    Tick,
}

/** The standard feedback constant for [haptic]. Pure, so the mapping is unit-tested. */
fun hapticType(haptic: Haptic): HapticFeedbackType = when (haptic) {
    Haptic.Confirm -> HapticFeedbackType.Confirm
    Haptic.Reject -> HapticFeedbackType.Reject
    Haptic.ToggleOn -> HapticFeedbackType.ToggleOn
    Haptic.ToggleOff -> HapticFeedbackType.ToggleOff
    Haptic.Tick -> HapticFeedbackType.SegmentTick
}

/**
 * Plays a [Haptic] on the composition's view. Keep it to moments the user caused and that matter (a
 * decision, a toggle, a step), never to frequent events such as streamed text.
 */
@Stable
class LocusHaptics internal constructor(private val feedback: HapticFeedback) {
    fun perform(haptic: Haptic) = feedback.performHapticFeedback(hapticType(haptic))

    fun confirm() = perform(Haptic.Confirm)

    fun reject() = perform(Haptic.Reject)

    /** [on] is the switch's new state. */
    fun toggle(on: Boolean) = perform(if (on) Haptic.ToggleOn else Haptic.ToggleOff)

    fun tick() = perform(Haptic.Tick)
}

/** The [LocusHaptics] for this composition. */
@Composable
fun rememberLocusHaptics(): LocusHaptics {
    val feedback = LocalHapticFeedback.current
    return remember(feedback) { LocusHaptics(feedback) }
}
