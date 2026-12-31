package dev.locus.core.ondevice

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Moves a download's job to the foreground, or updates its notification ([show]). Android refuses that while Locus is in
 * the background, as when WorkManager starts the job again after Wi-Fi came back (#888). The download then goes on as
 * an ordinary job: Android may stop it after some minutes, and WorkManager starts it again from the partial file. Each
 * progress update asks again, so it's back in the foreground once Locus is opened.
 */
internal suspend fun inForegroundIfAllowed(show: suspend () -> Unit) {
    try {
        show()
    } catch (e: kotlinx.coroutines.CancellationException) { // An IllegalStateException too, and never swallowed.
        throw e
    } catch (_: IllegalStateException) {
        // Refused: the download itself doesn't need it.
    }
}

/**
 * Downloads an on-device model in the foreground (with a progress notification) so it survives leaving
 * the app, or as an ordinary job where Android doesn't allow that ([inForegroundIfAllowed]). A lost connection or a server error retries with WorkManager's backoff ([DownloadRetry]).
 */
@HiltWorker
class ModelDownloadWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val models: OnDeviceModels,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_MODEL) ?: return Result.failure()
        val name = models.model(id)?.name ?: return Result.failure()
        return job(models, id, inputData.getBoolean(KEY_WIFI_ONLY, true)) { bytes, total -> setForeground(foregroundInfo(DownloadNotificationIds.liteRt(id), name, bytes, total)) }
    }

    private fun foregroundInfo(notificationId: Int, name: String, bytes: Long, total: Long): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        val res = applicationContext.resources
        manager.createNotificationChannel(NotificationChannel(CHANNEL, res.getString(R.string.ondevice_download_channel), NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setColor(ContextCompat.getColor(applicationContext, R.color.ondevice_notice))
            .setContentTitle(res.getString(R.string.ondevice_download_title, name))
            .setContentText(
                if (total > 0) res.getString(R.string.ondevice_download_megabytes, bytes / 1_000_000, total / 1_000_000)
                else res.getString(R.string.ondevice_download_starting),
            )
            .setProgress(100, if (total > 0) (bytes * 100 / total).toInt() else 0, total == 0L)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(notificationId, notification)
    }

    companion object {
        const val KEY_MODEL = "model"
        /** Whether the job waits for an unmetered network, so the row says so again after a restart. */
        const val KEY_WIFI_ONLY = "wifiOnly"

        /**
         * The job itself, apart from Android's worker: [foreground] shows the notification (first with
         * no bytes). What [doWork] returns: retry for a transient failure while [DownloadRetry] allows,
         * failure for anything else or once it no longer does.
         */
        suspend fun job(models: OnDeviceModels, id: String, wifiOnly: Boolean, foreground: suspend (Long, Long) -> Unit): Result {
            inForegroundIfAllowed { foreground(0, 0) }
            return when (models.runDownload(id, wifiOnly) { bytes, total -> inForegroundIfAllowed { foreground(bytes, total) } }) {
                DownloadOutcome.Done -> Result.success()
                // WorkManager's backoff (exponential from 30 s); the row shows the download waiting meanwhile.
                DownloadOutcome.RetryLater -> Result.retry()
                DownloadOutcome.Failed -> Result.failure()
            }
        }
        private const val CHANNEL = "model_downloads"
    }
}
