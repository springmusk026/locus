package dev.locus.core.linux

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * A program's life under structured concurrency (#533): one that's started is always stopped when its caller is
 * cancelled, whether that happens while it starts or while its output is read.
 */
object PipedLife {
    /**
     * Starts something with [start] that [stop] must end: started whole even if the caller is cancelled meanwhile (a
     * `withContext` hop would otherwise drop the started process with its result), then stopped at once and the
     * cancellation rethrown when the caller is no longer active. Nothing starts for a caller already cancelled.
     */
    suspend fun <T> startOwned(start: suspend () -> T, stop: suspend (T) -> Unit): T {
        currentCoroutineContext().ensureActive()
        val started = withContext(NonCancellable) { start() }
        if (!currentCoroutineContext().isActive) {
            withContext(NonCancellable) { stop(started) }
            currentCoroutineContext().ensureActive()
        }
        return started
    }

    /**
     * Runs [read] (blocking reads of a program's output) on the IO threads. A blocking read doesn't see a cancellation,
     * so a cancelled caller [stop]s the program, which ends its output and so the reads, and then waits for them to
     * finish: the caller is done only once nothing of the program is left. Stopping it can also break off a read with an
     * error of its own ("Stream closed"); a cancelled caller still sees its cancellation, not that error.
     */
    suspend fun <T> readStoppable(stop: suspend () -> Unit, read: suspend CoroutineScope.() -> T): T = runCatching {
        coroutineScope {
            val reading = async(Dispatchers.IO, block = read)
            try {
                reading.await()
            } catch (e: CancellationException) {
                withContext(NonCancellable) { stop() }
                throw e
            }
        }
    }.getOrElse { e ->
        currentCoroutineContext().ensureActive()
        throw e
    }
}
