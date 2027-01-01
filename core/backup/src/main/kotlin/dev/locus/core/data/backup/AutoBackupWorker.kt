package dev.locus.core.data.backup

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dev.locus.core.backup.AutoBackupRun
import dev.locus.core.backup.AutoBackupRunner
import dev.locus.core.backup.AutoBackupSchedule

/**
 * An automatic backup (docs/design/backup.md, "Automatic backups"), scheduled by [AutoBackupSchedule].
 * Problems only the user can fix (the folder, the password) succeed after they're recorded and the
 * user is told, so WorkManager doesn't try again and again; a passing write error is retried. A job Android
 * stops for time is recorded by the runner, since WorkManager ignores what a stopped job returns.
 *
 * It stays in the package it has always had: WorkManager saves its full name with the scheduled job, and couldn't find it
 * under another after an update.
 */
@HiltWorker
class AutoBackupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val runner: AutoBackupRunner,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val start = SystemClock.elapsedRealtime()
        return when (runner.run(runAttemptCount) { outOfTime(SystemClock.elapsedRealtime() - start) }) {
            AutoBackupRun.Done -> Result.success()
            AutoBackupRun.Retry -> Result.retry()
        }
    }

    /**
     * Whether Android stopped this job for time. Before Android 12 it doesn't say why, so a stop at the limit counts;
     * a run that ends by itself, however long it took, wasn't stopped.
     */
    private fun outOfTime(ranMillis: Long): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        stopReason == WorkInfo.STOP_REASON_TIMEOUT || stopReason == WorkInfo.STOP_REASON_QUOTA
    } else {
        isStopped && ranMillis >= NEAR_LIMIT_MILLIS
    }

    private companion object {
        /** Just under the 10 minutes a job may run. */
        const val NEAR_LIMIT_MILLIS = 590_000L
    }
}
