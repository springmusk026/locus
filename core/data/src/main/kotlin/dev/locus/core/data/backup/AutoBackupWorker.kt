package dev.locus.core.data.backup

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * An automatic backup (docs/design/backup.md, "Automatic backups"), scheduled by [AutoBackupSchedule].
 * Problems only the user can fix (the folder, the password) succeed after they're recorded and the
 * user is told, so WorkManager doesn't try again and again; a passing write error is retried.
 */
@HiltWorker
class AutoBackupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val runner: AutoBackupRunner,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = when (runner.run(runAttemptCount)) {
        AutoBackupRun.Done -> Result.success()
        AutoBackupRun.Retry -> Result.retry()
    }
}
