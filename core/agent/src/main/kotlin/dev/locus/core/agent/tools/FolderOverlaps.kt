package dev.locus.core.agent.tools

import dev.locus.core.model.ConnectedFolder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Whether two connected folders are one inside the other, as their storage app answers [ask] (null: it didn't say). An answer
 * is kept. Without one they count as overlapping, and it is asked again after [AGAIN_MS]; it gets [WAIT_MS], since it may never answer.
 */
internal class FolderOverlaps(private val clock: () -> Long, private val ask: (ConnectedFolder, ConnectedFolder) -> Boolean?) {
    private val answers = ConcurrentHashMap<Set<String>, Boolean>()
    private val silent = ConcurrentHashMap<Set<String>, Long>()

    fun of(a: ConnectedFolder, b: ConnectedFolder): Boolean {
        val pair = setOf(a.treeUri, b.treeUri)
        val waiting = silent[pair]?.let { clock() - it in 0 until AGAIN_MS } == true
        if (answers[pair] == null && !waiting) {
            // Also kept when it comes too late for this caller.
            val task = FutureTask { ask(a, b)?.let { answers[pair] = it } }
            thread(name = "folder-overlap", isDaemon = true) { task.run() }
            runCatching { task.get(WAIT_MS, TimeUnit.MILLISECONDS) }.onFailure { if (it is InterruptedException) Thread.currentThread().interrupt() }
            if (answers[pair] == null) silent[pair] = clock()
        }
        return answers[pair] ?: true
    }

    private companion object {
        const val WAIT_MS = 2_000L
        const val AGAIN_MS = 60_000L
    }
}
