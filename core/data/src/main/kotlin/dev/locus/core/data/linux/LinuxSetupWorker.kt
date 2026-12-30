package dev.locus.core.data.linux

import dev.locus.core.data.agent.OpenChatLink
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dev.locus.core.data.R
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.LinuxStatus
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutionException

/**
 * Runs a Linux install or reinstall ([LinuxSetup.execute]) as an expedited WorkManager job in the
 * foreground, with a progress notification, so it carries on when the user leaves the screen or the
 * app (docs/design/linux-setup.md). Cancelled through [Launcher.cancel], which [LinuxSetup.cancel] calls.
 *
 * It never retries on its own: an install that fails says why on the Linux card, and the user tries
 * again from there.
 */
@HiltWorker
class LinuxSetupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val setup: LinuxSetup,
) : CoroutineWorker(context, params) {

    private val resources get() = applicationContext.resources

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(resources.getString(R.string.data_linux_notification_setting_up), null)

    override suspend fun doWork(): Result = try {
        work()
    } finally {
        // A job stopped before it reached execute (or failed on the way) must not leave the card on "Starting".
        setup.jobEnded(inputData.getString(KEY_RUN).orEmpty(), stopped = isStopped)
    }

    private suspend fun work(): Result {
        val packages = inputData.getStringArray(KEY_PACKAGES).orEmpty().mapNotNull { name -> LinuxPackage.entries.firstOrNull { it.name == name } }
        val request = LinuxSetupRequest(packages, reinstall = inputData.getBoolean(KEY_REINSTALL, false), run = inputData.getString(KEY_RUN).orEmpty(), finishUpdate = inputData.getBoolean(KEY_FINISH, false), packagesAgain = inputData.getStringArray(KEY_AGAIN).orEmpty().toList())
        // Android may refuse a foreground start (the app went to the background first); the install
        // still runs, as ordinary expedited work.
        runCatching { setForeground(foregroundInfo(resources.getString(R.string.data_linux_notification_setting_up), null)) }
        coroutineScope {
            val progress = launch {
                combine(setup.status, setup.state) { status, state ->
                    val installing = status as? LinuxStatus.Installing
                    (installing?.stepText ?: state.phase ?: EngineText.Res(R.string.data_linux_notification_setting_up)).asString(resources) to
                        (installing?.fraction ?: state.progress)
                }
                    // At most one update per percent, so the notification isn't rebuilt per chunk.
                    .distinctUntilChanged { a, b -> a.first == b.first && percent(a.second) == percent(b.second) }
                    .collect { (step, fraction) -> runCatching { setForeground(foregroundInfo(step, fraction)) } }
            }
            try {
                setup.execute(request)
            } finally {
                progress.cancel()
            }
        }
        return Result.success()
    }

    private fun percent(fraction: Float?) = fraction?.let { (it * 100).toInt() }

    private fun foregroundInfo(step: String, fraction: Float?): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, resources.getString(R.string.data_linux_notification_channel), NotificationManager.IMPORTANCE_LOW))
        val open = applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName)?.let {
            PendingIntent.getActivity(applicationContext, 0, OpenChatLink.markHome(it), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val cancel = WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setColor(ContextCompat.getColor(applicationContext, R.color.data_notice_locus))
            .setContentTitle(resources.getString(R.string.data_linux_notification_title))
            .setContentText(step)
            .setProgress(100, ((fraction ?: 0f) * 100).toInt(), fraction == null)
            .setContentIntent(open)
            .addAction(0, resources.getString(R.string.data_linux_notification_cancel), cancel)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(NOTIFICATION_ID, notification)
    }

    /** Starts and cancels the one Linux setup job. */
    class Launcher(private val context: Context) : LinuxSetup.Background {
        override fun start(request: LinuxSetupRequest, onRejected: (Throwable) -> Unit) {
            val work = OneTimeWorkRequestBuilder<LinuxSetupWorker>()
                .setInputData(
                    workDataOf(
                        KEY_PACKAGES to request.packages.map { it.name }.toTypedArray(),
                        KEY_REINSTALL to request.reinstall,
                        KEY_RUN to request.run,
                        KEY_FINISH to request.finishUpdate,
                        KEY_AGAIN to request.packagesAgain.toTypedArray(),
                    ),
                )
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            val result = WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, work).result
            // The enqueue itself can fail later (its database write); then no job will ever run.
            result.addListener({ runCatching { result.get() }.onFailure { onRejected((it as? ExecutionException)?.cause ?: it) } }, Runnable::run)
        }

        override fun cancel() {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }

    companion object {
        const val WORK_NAME = "linux-setup"
        private const val KEY_PACKAGES = "packages"
        private const val KEY_REINSTALL = "reinstall"
        private const val KEY_RUN = "run"
        private const val KEY_FINISH = "finishUpdate"
        private const val KEY_AGAIN = "packagesAgain"
        private const val CHANNEL = "linux_setup"
        private const val NOTIFICATION_ID = 8
    }
}
