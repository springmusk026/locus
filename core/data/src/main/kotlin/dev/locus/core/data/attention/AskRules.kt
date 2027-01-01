package dev.locus.core.data.attention

import dev.locus.core.data.lock.LockedNotifications
import dev.locus.core.model.AppLockSettings

/**
 * A button on a "needs you" notification or the Live Update, and whether it needs the phone unlocked
 * (docs/design/needs-you.md, docs/design/app-lock.md). Allow and Continue do, and so does any answer to a coding
 * agent's question: the agent acts on it at once, so it isn't given from a lock screen. With Lock Locus on every
 * button does ([LockedNotifications.authenticationRequired]). The receivers check [needsUnlock] again when the answer
 * arrives ([NotificationAnswerGate]).
 */
internal enum class AskButton(
    /** Acts only with the phone unlocked, and Lock Locus's session too when it's on. */
    val needsUnlock: Boolean,
) {
    ALLOW(true),
    DENY(false),
    CONTINUE(true),
    STOP(false),
    /** An answer to Locus's own `ask_user` question. */
    LOCUS_ANSWER(false),
    /** A choice or Reply for a coding agent's question. */
    AGENT_ANSWER(true),
    /** A message typed into a finished notification: it starts a run, so it isn't sent from a lock screen. */
    CHAT_REPLY(true),
    /** More screen-off time for the run going on: it costs battery and allows nothing else. */
    KEEP_GOING(false),
    ;

    /** Whether the button asks for the unlock first (`setAuthenticationRequired`). */
    fun unlock(lock: AppLockSettings): Boolean = LockedNotifications.authenticationRequired(lock, needsUnlock)

    /**
     * Whether it's offered at all: one that needs the unlock only on Android 12+, where Android can ask for it, and
     * never with Lock Locus on (its session would have to be open too, so the tap opens Locus instead).
     */
    fun offered(lock: AppLockSettings, sdk: Int): Boolean = LockedNotifications.actionOffered(lock, sdk, needsUnlock)

    companion object {
        /** Allow or Deny on an approval (Locus's or a coding agent's permission). */
        fun approval(approve: Boolean): AskButton = if (approve) ALLOW else DENY

        /** Continue or Stop on a budget pause. */
        fun budget(continueTask: Boolean): AskButton = if (continueTask) CONTINUE else STOP
    }
}

/**
 * The lock as the notifications read it. [known] is false until [dev.locus.core.data.lock.AppLock] has read its
 * settings: until then every chat counts as locked and the lock as on, so nothing is named or answered early.
 */
internal data class AskLock(val settings: AppLockSettings, val known: Boolean) {
    /** A chat whose words stay out of notifications. */
    fun locked(chatId: String): Boolean = !known || chatId in settings.lockedChats

    /** The settings for [LockedNotifications]: with the lock not read yet, as if it were on. */
    val privacy: AppLockSettings get() = if (known) settings else settings.copy(enabled = true)

    companion object {
        fun of(settings: AppLockSettings?): AskLock = if (settings == null) AskLock(AppLockSettings(enabled = true), known = false) else AskLock(settings, known = true)
    }
}
