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
) {
    val configured: Boolean get() = enabled && folderUri != null

    companion object {
        const val DAILY = 1
        const val WEEKLY = 7
        const val DEFAULT_KEEP = 5
        val KEEP_CHOICES = listOf(1, 3, 5, 10)
    }
}
