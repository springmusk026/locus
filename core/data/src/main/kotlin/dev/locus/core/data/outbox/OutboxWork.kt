package dev.locus.core.data.outbox

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/** The outbox's WorkManager side, behind an interface so [ReachMeOutbox] runs in JVM tests without WorkManager. */
fun interface OutboxWork {
    /** Runs [ReachMeOutboxWorker] at [atMillis] (or as soon as there's a network), replacing the run waiting before. */
    fun schedule(atMillis: Long)
}

/**
 * [OutboxWork] on WorkManager: one unique one-time run, held until the phone has a network. REPLACE, so a result
 * queued sooner than the waiting run brings it forward. [ReachMeOutbox] schedules only under its lock, so a new
 * schedule never replaces a run that's sending.
 */
internal class WorkManagerOutboxWork(private val context: Context, private val clock: () -> Long = System::currentTimeMillis) : OutboxWork {
    override fun schedule(atMillis: Long) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<ReachMeOutboxWorker>()
                .setInitialDelay((atMillis - clock()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build(),
        )
    }

    companion object {
        const val WORK_NAME = "reach-me-outbox"
    }
}

/** Whether the phone has a network that reaches the internet (Android has validated it). */
internal fun validatedNetwork(context: Context): Boolean {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
    val caps = cm.getNetworkCapabilities(cm.activeNetwork)
    return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}
