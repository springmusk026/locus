package dev.locus.store.play

import com.google.android.gms.tasks.Task
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * A Play [Task]'s result, suspending until it has one: what app-update-ktx's `await` does, without
 * that library's old fragment and coroutines dependencies. A cancelled task throws [PlayTaskCancelled],
 * not a [CancellationException]: Play gave up, the coroutine didn't, and the caller says so.
 */
internal suspend fun <T> Task<T>.await(): T {
    if (isComplete) return outcome()
    return suspendCancellableCoroutine { continuation ->
        addOnCompleteListener { task ->
            runCatching { task.outcome() }
                .onSuccess { continuation.resume(it) }
                .onFailure { continuation.resumeWithException(it) }
        }
    }
}

private fun <T> Task<T>.outcome(): T = when {
    isCanceled -> throw PlayTaskCancelled()
    isSuccessful -> result
    else -> throw exception ?: IllegalStateException("The Play task failed without an exception")
}

/** Play cancelled the task (it stopped answering, or Play itself was updated or stopped). */
internal class PlayTaskCancelled : IllegalStateException("The Play task was cancelled")
