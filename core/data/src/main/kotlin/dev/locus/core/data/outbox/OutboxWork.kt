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
interface OutboxWork {
    /** Runs [ReachMeOutboxWorker] at [atMillis] (or as soon as there's a network after it), replacing the run waiting before. */
    fun schedule(atMillis: Long)

    /** Drops the waiting run: nothing is left to send. */
    fun cancel()
}

/**
 * [OutboxWork] on WorkManager: one unique one-time run, held until the phone has a network. REPLACE puts the run at
 * whatever time [ReachMeOutbox] asks for, sooner or later than the one waiting; it always asks for its earliest due
 * row, so nothing is pushed back past its time. REPLACE also cancels a worker that is running, including the one
 * asking: [ReachMeOutbox] schedules only under its lock, and its sends, their outcome and the next schedule run in
 * NonCancellable, so a cancelled worker never leaves a send half-recorded; the run just enqueued takes over.
 */
internal class WorkManagerOutboxWork(private val context: Context, private val clock: () -> Long = System::currentTimeMillis) : OutboxWork {
    private val manager get() = WorkManager.getInstance(context)

    override fun schedule(atMillis: Long) {
        manager.enqueueUniqueWork(
            WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<ReachMeOutboxWorker>()
                .setInitialDelay((atMillis - clock()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build(),
        )
    }

    override fun cancel() {
        manager.cancelUniqueWork(WORK_NAME)
    }

    companion object {
        const val WORK_NAME = "reach-me-outbox"
    }
}

/**
 * Whether the phone has a network that says it reaches the internet. Not Android's VALIDATED check: behind a captive
 * portal, or where Google's check is blocked, a channel on the local network or a reachable server still works, and
 * Retry should try it rather than say "offline".
 */
internal fun onInternet(context: Context): Boolean {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
    return cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
}
