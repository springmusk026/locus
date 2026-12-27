package dev.locus.core.model

import kotlinx.serialization.Serializable

/** How the last automatic backup ended (docs/design/backup.md, "Automatic backups"). */
@Serializable
enum class AutoBackupOutcome {
    Success,

    /** Locus no longer has access to the chosen folder; the user has to pick it again. */
    FolderLost,

    /** No password is saved for automatic backups. */
    PasswordNeeded,

    /** A password is saved but its key can't open it any more; nothing was written. */
    KeyLost,

    /** The phone's key store wasn't ready (a passing Keystore error); tried again at the next backup. */
    KeyUnavailable,

    /** Android stopped it before it was done, for the time it gives background work (about 10 minutes); tried again later. */
    OutOfTime,

    /** Anything else, with [AutoBackupSettings.lastMessage] saying what. */
    Failed,
}

/**
 * Automatic backups' settings and last run. Kept in their own file, outside settings.json, so a
 * restored backup never brings another phone's folder or status with it.
 */
@Serializable
data class AutoBackupSettings(
    val enabled: Boolean = false,
    /** 1 (daily) or 7 (weekly). */
    val everyDays: Int = DAILY,
    /** How many automatic backups to keep in the folder. */
    val keep: Int = DEFAULT_KEEP,
    /** The folder's SAF tree URI, with a persisted read and write grant. */
    val folderUri: String? = null,
    /** The folder's name as the picker showed it. */
    val folderName: String? = null,
    val lastRunAt: Long? = null,
    val lastOutcome: AutoBackupOutcome? = null,
    /** For [AutoBackupOutcome.Failed]: what went wrong. */
    val lastMessage: String? = null,
    val lastSuccessAt: Long? = null,
    /** The last backup was made while the saved keys couldn't be read, so it wasn't checked for them. */
    val lastKeysUnread: Boolean = false,
    /**
     * The automatic backup being written, named before the file is made and cleared once it's finished or
     * deleted. Still set at the next run means the process died mid-write: that file is deleted then.
     */
    val writing: String? = null,
    /** The folder ([folderUri]) [writing] is in. A file of that name in any other folder isn't Locus's leftover. */
    val writingIn: String? = null,
    /** Turning on: the password is saved and the folder picker is open (it survives the process dying). */
    val setupPending: Boolean = false,
    /**
     * Per folder URI, the automatic backups this install made there (or was told to count). Retention deletes only
     * these. Kept when the folder changes or automatic backups are turned off, so picking the same folder again
     * carries on. This file never goes into a backup, so a restored phone starts with no records.
     */
    val recorded: Map<String, List<String>> = emptyMap(),
    /**
     * [writing] is being checked: set before the check opens the file. Still set at the next run means that check
     * never ended (the provider blocked, or the job was stopped), so the next run gives up on it.
     */
    val checking: String? = null,
    /**
     * Home's backup reminder is over: dismissed, a manual backup was saved, or a backup was restored here. In this file
     * because no backup carries it, so it says what happened on this phone.
     */
    val reminderClosed: Boolean = false,
) {
    val configured: Boolean get() = enabled && folderUri != null

    /**
     * Whether Home may still offer to set up backups: not once automatic backups were turned on or have worked, even if
     * they are off now ([folderUri] and [recorded] stay), nor after [reminderClosed].
     */
    val mayRemind: Boolean
        get() = !reminderClosed && !enabled && folderUri == null && lastSuccessAt == null && recorded.isEmpty()

    /** Stopped until the user enters the password again: the schedule stays off so nothing re-notifies daily. */
    val needsPassword: Boolean get() = lastOutcome == AutoBackupOutcome.KeyLost || lastOutcome == AutoBackupOutcome.PasswordNeeded

    companion object {
        const val DAILY = 1
        const val WEEKLY = 7
        const val DEFAULT_KEEP = 5
        val KEEP_CHOICES = listOf(1, 3, 5, 10)
    }
}
