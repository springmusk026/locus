package dev.locus.core.data.repository

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** How long a delete waits for a draft's or a queue's own thread to have removed the files; the next start tries again. */
internal const val WRITER_WAIT_MS = 5_000L

/**
 * Runs [delete] on [writer], after the writes it already has, and returns once it's done: whether it says all went.
 * False too when the thread hasn't got to it in [WRITER_WAIT_MS].
 */
internal suspend fun deletedOn(writer: (Runnable) -> Unit, delete: () -> Boolean): Boolean {
    val done = CompletableDeferred<Boolean>()
    writer(Runnable { done.complete(runCatching(delete).getOrDefault(false)) })
    return withTimeoutOrNull(WRITER_WAIT_MS) { done.await() } ?: false
}

/** Deletes chat [chatId]'s file in this folder ([suffix]) with the temporary or set-aside copies beside it; false when one is still there. */
internal fun File.deleteSaved(chatId: String, suffix: String): Boolean =
    listOf("", ".tmp", ".corrupt").map { File(this, chatId + suffix + it) }.map { it.delete() || !it.exists() }.all { it }
