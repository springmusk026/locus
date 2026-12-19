package dev.locus.core.data.outbox

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException

/**
 * Sends what the reach-me outbox has due ([ReachMeOutbox.flush]), which also schedules the next run for when the next
 * result is due. A failure (the database, say) is retried with WorkManager's backoff.
 */
@HiltWorker
class ReachMeOutboxWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val outbox: ReachMeOutbox,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        outbox.flush()
        Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
        // Anything that stopped the flush is tried again later; the rows say where each result stands.
        Result.retry()
    }
}
