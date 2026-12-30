package dev.locus.core.data.backup

import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

/**
 * What the restore notice tells the user after a start (docs/design/backup.md, "Telling the user"): a restore that
 * didn't finish, scheduled tasks that couldn't be set up again, and restored connectors something was left out of or that wait for a review.
 * Each is kept until it's dismissed. [BackupRestoreNotices] is the app's.
 */
interface RestoreNotices {
    /** A restore that didn't finish on an earlier start (rolled back), for a one-time notice; null if none. */
    suspend fun restoreFailure(): RestoreFailure?

    /** The user has seen the notice about a restore that didn't finish. */
    suspend fun dismissRestoreFailure()

    /** Why scheduled tasks couldn't be set up again after a restore: the recorded reason, then any new one. */
    fun rescheduleFailures(): Flow<String?>

    /** The user has seen the reschedule notice. */
    suspend fun dismissRescheduleFailure()

    /**
     * The names of the restored connectors that miss something a backup without keys left out, once the restore is
     * final; read again when it becomes final in this process. Null when there's nothing to say.
     */
    fun missingConnectors(): Flow<List<String>?>

    /** The names of the restored connectors that wait for the user's review because they run a command; else like [missingConnectors]. */
    fun waitingConnectors(): Flow<List<String>?>

    /** The user has seen the notice naming either. */
    suspend fun dismissMissingConnectors()
}

/** [RestoreNotices] as [BackupManager] keeps them. */
class BackupRestoreNotices @Inject constructor(private val backup: BackupManager) : RestoreNotices {
    override suspend fun restoreFailure(): RestoreFailure? = backup.restoreFailure()

    override suspend fun dismissRestoreFailure() = backup.dismissRestoreFailure()

    override fun rescheduleFailures(): Flow<String?> = backup.rescheduleFailures()

    override suspend fun dismissRescheduleFailure() = backup.dismissRescheduleFailure()

    override fun missingConnectors(): Flow<List<String>?> = backup.missingConnectors()

    override fun waitingConnectors(): Flow<List<String>?> = backup.waitingConnectors()

    override suspend fun dismissMissingConnectors() = backup.dismissMissingConnectors()
}
