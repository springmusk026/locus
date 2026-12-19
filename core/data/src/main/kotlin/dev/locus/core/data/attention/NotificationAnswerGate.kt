package dev.locus.core.data.attention

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.os.Handler
import android.os.Looper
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
 * They act only with the phone unlocked, the request's chat not a locked chat, and, with Lock Locus on, its session
 * open as it would be if Locus came to the screen now ([AppLockStatus.lockedAt]); lock settings not read yet, or a
 * request whose chat isn't known, count as locked. Deny, Stop and Locus's own question answers always act. Pure.
 */
internal object NotificationAnswerGate {
    enum class Decision {
        ACT,
        REFUSE,

        /** Refused only because the phone reads locked: it may be a moment from unlocking, so check again. */
        WAIT_FOR_DEVICE,
    }

    fun decide(button: AskButton, state: UnlockState, chatId: String?): Decision {
        val lock = state.lock
        return when {
            !button.needsUnlock -> Decision.ACT
            lock == null || lock.lockedAt(state.now) || chatId == null || chatId in lock.settings.lockedChats -> Decision.REFUSE
            state.deviceLocked -> Decision.WAIT_FOR_DEVICE
            else -> Decision.ACT
        }
    }

    fun allows(button: AskButton, state: UnlockState, chatId: String?): Boolean = decide(button, state, chatId) == Decision.ACT

    /** How often, and how many more times, a phone that reads locked is checked again (about 1.5 s in all). */
    const val RECHECK_MS = 250L
    const val RECHECKS = 6
}

/** What [gateNotificationAnswer] reads and waits with: Android's in the receivers ([ReceiverAnswerCheck]), a fake in tests. */
internal interface AnswerCheck {
    fun read(): UnlockState

    /** Runs [block] after [millis]. */
    fun later(millis: Long, block: () -> Unit)

    /** The decision is made and carried out: the receiver's work is done. */
    fun finish()
}

/**
 * Carries out [button]'s answer for a request in chat [chatId] as [NotificationAnswerGate] decides: [act] it, or
 * [refuse] (nothing is answered and the request waits). The system may send the action just as the keyguard goes,
 * while the phone still reads locked, so when that's the only reason it's checked again every
 * [NotificationAnswerGate.RECHECK_MS] before refusing. [AnswerCheck.finish] is called once, on every path.
 */
internal fun gateNotificationAnswer(button: AskButton, chatId: String?, check: AnswerCheck, act: () -> Unit, refuse: () -> Unit) {
    fun attempt(left: Int) {
        val decision = runCatching { NotificationAnswerGate.decide(button, check.read(), chatId) }.getOrDefault(NotificationAnswerGate.Decision.REFUSE)
        if (decision == NotificationAnswerGate.Decision.WAIT_FOR_DEVICE && left > 0) {
            val waiting = runCatching { check.later(NotificationAnswerGate.RECHECK_MS) { attempt(left - 1) } }.isSuccess
            if (waiting) return
        }
        try {
            if (decision == NotificationAnswerGate.Decision.ACT) act() else refuse()
        } finally {
            check.finish()
        }
    }
    attempt(NotificationAnswerGate.RECHECKS)
}

/**
 * A receiver's [AnswerCheck]: it keeps the broadcast alive ([BroadcastReceiver.goAsync]) while it checks again, on
 * the main thread like the receiver itself (each check only reads the keyguard's state).
 */
internal class ReceiverAnswerCheck(receiver: BroadcastReceiver, private val context: Context, private val appLock: AppLock) : AnswerCheck {
    private val pending: BroadcastReceiver.PendingResult? = receiver.goAsync()

    override fun read(): UnlockState = UnlockState.read(context, appLock)

    override fun later(millis: Long, block: () -> Unit) {
        check(main.postDelayed(block, millis)) { "main looper gone" }
    }

    override fun finish() {
        pending?.finish()
    }

    private companion object {
        val main by lazy { Handler(Looper.getMainLooper()) }
    }
}

/**
 * The chat of Locus's approval [key] ([dev.locus.core.agent.ApprovalKeys]): the key's own, or for a bare call id
 * (from before keys) the waiting item's, [listed]. Null when neither names one: the gate then counts it as locked.
 */
internal fun approvalChat(key: String, listed: String?): String? =
    if (dev.locus.core.agent.ApprovalKeys.isBare(key)) listed else key.removeSuffix(dev.locus.core.agent.ApprovalKeys.callId(key)).dropLast(1).ifEmpty { null }
