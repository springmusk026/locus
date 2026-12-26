package dev.locus.core.data.repository

import dev.locus.core.model.FileTrees
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream

/**
 * The file an attachment is being copied into. [drop] removes it at once, also while the copy still waits for a read that
 * may never return (a file in the cloud), and only while it's this copy's: its name may be another file's afterwards.
 */
internal class CancellableCopy {
    private var file: File? = null
    private var dropped = false

    /** [made] is this copy's from now on; [out] writes to it until it's dropped. */
    fun into(made: File, out: OutputStream): OutputStream {
        synchronized(this) { file = made }
        stopIfDropped()
        return object : FilterOutputStream(out) {
            override fun write(b: ByteArray, off: Int, len: Int) {
                stopIfDropped()
                out.write(b, off, len)
            }
        }
    }

    @Synchronized
    fun drop() {
        dropped = true
        file?.let(FileTrees::delete)
        file = null
    }

    private fun stopIfDropped() {
        if (synchronized(this) { dropped }) {
            drop()
            throw CancellationException("The copy was cancelled.")
        }
    }
}

/**
 * [work], whose copy goes when it's cancelled: at once while it runs, and also when it's done but nobody is left to take
 * the result.
 */
internal suspend fun <T> droppedIfCancelled(io: CoroutineDispatcher, work: suspend (CancellableCopy) -> T): T {
    val copy = CancellableCopy()
    return try {
        coroutineScope {
            var done = false
            val watch = launch(io, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!done) copy.drop()
                }
            }
            work(copy).also {
                done = true
                watch.cancel()
            }
        }
    } catch (e: CancellationException) {
        withContext(NonCancellable + io) { copy.drop() }
        throw e
    }
}
