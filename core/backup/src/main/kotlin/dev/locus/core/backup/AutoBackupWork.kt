package dev.locus.core.backup

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.locus.core.data.backup.AutoBackupWorker
import dev.locus.core.model.AutoBackupSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import java.util.concurrent.TimeUnit

/** Automatic backups' WorkManager schedule, behind an interface so [AutoBackups] runs in JVM tests. */
interface AutoBackupWork {
    fun schedule(everyDays: Int)

    fun cancel()

    /** One backup now, without waiting for the phone to charge and be idle. */
    fun runNow()

    /** True while a backup runs, or one asked for with [runNow] waits to start. */
    val running: Flow<Boolean>
}

/** When automatic backups run: every day or week, only while the phone charges and is idle, not on low storage. */
object AutoBackupSchedule {
    const val WORK_NAME = "auto-backup"
    const val NOW_NAME = "auto-backup-now"

    fun constraints(): Constraints = Constraints.Builder()
        .setRequiresCharging(true)
        .setRequiresDeviceIdle(true)
        .setRequiresStorageNotLow(true)
        .build()

    fun request(everyDays: Int): PeriodicWorkRequest =
        PeriodicWorkRequestBuilder<AutoBackupWorker>(everyDays.coerceIn(AutoBackupSettings.DAILY, AutoBackupSettings.WEEKLY).toLong(), TimeUnit.DAYS)
            .setConstraints(constraints())
            .build()

    /** "Back up now": the same job, without the charging and idle conditions. */
    fun nowRequest(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<AutoBackupWorker>()
        .setConstraints(Constraints.Builder().setRequiresStorageNotLow(true).build())
        .build()
}

internal class WorkManagerAutoBackupWork(private val context: Context) : AutoBackupWork {
    private val manager get() = WorkManager.getInstance(context)

    // UPDATE keeps the enqueue time, so scheduling at every start doesn't push the next backup back,
    // and a new interval replaces the old one.
    override fun schedule(everyDays: Int) {
        manager.enqueueUniquePeriodicWork(AutoBackupSchedule.WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, AutoBackupSchedule.request(everyDays))
    }

    override fun cancel() {
        manager.cancelUniqueWork(AutoBackupSchedule.WORK_NAME)
        manager.cancelUniqueWork(AutoBackupSchedule.NOW_NAME)
    }

    override fun runNow() {
        manager.enqueueUniqueWork(AutoBackupSchedule.NOW_NAME, ExistingWorkPolicy.KEEP, AutoBackupSchedule.nowRequest())
    }

    override val running: Flow<Boolean>
        get() = combine(
            manager.getWorkInfosForUniqueWorkFlow(AutoBackupSchedule.WORK_NAME),
            manager.getWorkInfosForUniqueWorkFlow(AutoBackupSchedule.NOW_NAME),
        ) { periodic, now ->
            periodic.any { it.state == WorkInfo.State.RUNNING } ||
                now.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
        }.distinctUntilChanged()
}
