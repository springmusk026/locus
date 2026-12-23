package dev.locus.feature.chat.voice

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalHapticFeedback
import kotlinx.coroutines.delay

/** [VoiceSession.tick], for as long as voice mode is open. */
internal suspend fun VoiceSession.keepTime(): Nothing {
    while (true) {
        delay(VoiceSession.TICK_MS)
        tick()
    }
}

/** What the screen being on is for. */
internal enum class ScreenUse {
    /** Someone talks or listens. */
    TALKING,

    /** The agent works, and now and then says what it is doing. */
    WAITING,

    /** Voice mode waits for a tap, or is over: the phone's own screen timeout applies. */
    NONE,
}

internal val VoicePhase.screenUse: ScreenUse
    get() = when (this) {
        is VoicePhase.Listening -> if (purpose == ListenFor.STOP) ScreenUse.WAITING else ScreenUse.TALKING
        is VoicePhase.Speaking -> if (kind == SpeechKind.REPLY || kind == SpeechKind.PROMPT) ScreenUse.TALKING else ScreenUse.WAITING
        is VoicePhase.Working -> ScreenUse.WAITING
        is VoicePhase.Idle, is VoicePhase.TapApproval, is VoicePhase.TapScreen, is VoicePhase.Paused, is VoicePhase.Failed,
        VoicePhase.Ended,
        -> ScreenUse.NONE
    }

/** How long the screen stays on for an agent that only works. */
internal const val WORKING_AWAKE_MS = 10 * 60_000L

/**
 * Keeps the screen on while voice mode listens, talks or waits for the agent (for at most [WORKING_AWAKE_MS]): the screen
 * going off ends the conversation, as voice mode listens only while it is visible. A property of the view, not a wake
 * lock: it ends with this composable, and Android ignores it while the window isn't visible.
 */
@Composable
internal fun KeepScreenOn(phase: VoicePhase) {
    val use = phase.screenUse
    var waitedLong by remember { mutableStateOf(false) }
    LaunchedEffect(use) {
        waitedLong = false
        if (use == ScreenUse.WAITING) {
            delay(WORKING_AWAKE_MS)
            waitedLong = true
        }
    }
    if (use == ScreenUse.TALKING || (use == ScreenUse.WAITING && !waitedLong)) Spacer(Modifier.keepScreenOn())
}

/** A short vibration when the microphone went off by itself, for someone who isn't looking. Follows the phone's touch feedback. */
@Composable
internal fun BuzzWhenMicStops(phase: VoicePhase) {
    val haptics = LocalHapticFeedback.current
    var listening by remember { mutableStateOf(false) }
    LaunchedEffect(phase) {
        val waits = phase is VoicePhase.Idle || phase is VoicePhase.Paused || phase is VoicePhase.Failed
        if (listening && waits) haptics.performHapticFeedback(HapticFeedbackType.Reject)
        listening = phase is VoicePhase.Listening
    }
}
