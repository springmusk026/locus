package dev.locus.core.ondevice

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Downloads an on-device model in the foreground (with a progress notification) so it survives leaving
 * the app. A lost connection or a server error retries with WorkManager's backoff ([DownloadRetry]).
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
            try {
                foreground(0, 0)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                // Android can refuse a foreground service from the background; the row must say so, not spin.
                models.failed(id, "Android didn't let the download start in the background (${e.message}). Open Locus and try again.")
                return Result.failure()
            }
            return when (models.runDownload(id, wifiOnly, foreground)) {
                DownloadOutcome.Done -> Result.success()
                // WorkManager's backoff (exponential from 30 s); the row shows the download waiting meanwhile.
                DownloadOutcome.RetryLater -> Result.retry()
                DownloadOutcome.Failed -> Result.failure()
            }
        }
        private const val CHANNEL = "model_downloads"
    }
}
