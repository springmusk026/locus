package dev.locus.core.ondevice

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** A model download job WorkManager still holds: waiting for its network or its next try, or running. [unmeteredOnly]: it needs Wi-Fi. */
data class PendingJob(val unmeteredOnly: Boolean)

/**
 * The model downloads' WorkManager jobs, by unique work name, for [OnDeviceModels] and
 * [dev.locus.core.ondevice.gguf.GgufDownloads]. Open so JVM tests replace WorkManager.
 */
open class ModelJobs @Inject constructor(@param:ApplicationContext private val context: Context) {

    open fun enqueue(workName: String, request: OneTimeWorkRequest, policy: ExistingWorkPolicy) {
        WorkManager.getInstance(context).enqueueUniqueWork(workName, policy, request)
    }

    open fun cancel(workName: String) {
        WorkManager.getInstance(context).cancelUniqueWork(workName)
    }

    /** The job of [workName] while it's unfinished; null when it ended, there is none, or WorkManager isn't available (JVM tests). */
    open fun pending(workName: String): PendingJob? =
        runCatching { WorkManager.getInstance(context).getWorkInfosForUniqueWork(workName).get() }.getOrNull().orEmpty()
            .firstOrNull { !it.state.isFinished }
            ?.let { PendingJob(unmeteredOnly = it.constraints.requiredNetworkType == NetworkType.UNMETERED) }
}
