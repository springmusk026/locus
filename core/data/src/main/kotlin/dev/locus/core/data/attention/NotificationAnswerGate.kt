package dev.locus.core.data.attention

import android.app.KeyguardManager
import android.content.Context
import dev.locus.core.data.lock.AppLock
import dev.locus.core.model.AppLockStatus

/**
 * What an answer from a notification is checked against when it arrives: whether the phone is locked, and Lock
 * Locus's status ([AppLock.status], null until its settings are read) at [now] (elapsed realtime).
 */
internal data class UnlockState(val deviceLocked: Boolean, val lock: AppLockStatus?, val now: Long) {
    companion object {
        /** The state right now. A phone whose lock state can't be read counts as locked. */
        fun read(context: Context, appLock: AppLock): UnlockState = UnlockState(
            deviceLocked = runCatching { context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked }.getOrNull() ?: true,
            lock = appLock.status.value,
            now = appLock.now(),
        )
    }
}

/**
 * Whether a notification's answer may act now (docs/design/app-lock.md, "Notifications"). `setAuthenticationRequired`
 * is applied by the system only when the user taps; a notification action can be sent without the user's tap, so
 * ones that need the unlock ([AskButton.needsUnlock]: Allow, Continue, a coding agent's answers) check it again here.
 * They act only with the phone unlocked and, with Lock Locus on, with its session open as it would be if Locus came
 * to the screen now ([AppLockStatus.lockedAt]); lock settings not read yet count as locked. Deny, Stop and Locus's
 * own question answers always act. Pure.
 */
internal object NotificationAnswerGate {
    fun allows(button: AskButton, state: UnlockState): Boolean =
        !button.needsUnlock || (!state.deviceLocked && state.lock?.lockedAt(state.now) == false)
}

/**
 * Allow or Deny for Locus's approval [callId], from its notification: [answer] it, or, refused, leave it waiting and
 * [openLocus] (its notification alerts again, and its tap opens the chat).
 */
internal fun approvalFromNotification(callId: String, approve: Boolean, state: UnlockState, answer: (String, Boolean) -> Unit, openLocus: (String) -> Unit) {
    if (NotificationAnswerGate.allows(AskButton.approval(approve), state)) answer(callId, approve) else openLocus(callId)
}

/** Continue or Stop for chat [chatId]'s budget pause, from its notification; as [approvalFromNotification]. */
internal fun budgetFromNotification(chatId: String, continueTask: Boolean, state: UnlockState, answer: (String, Boolean) -> Unit, openLocus: (String) -> Unit) {
    if (NotificationAnswerGate.allows(AskButton.budget(continueTask), state)) answer(chatId, continueTask) else openLocus(chatId)
}
