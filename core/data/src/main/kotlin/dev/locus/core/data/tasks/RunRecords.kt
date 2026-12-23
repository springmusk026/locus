package dev.locus.core.data.tasks

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.model.TaskRunOutcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a run did, kept by its work id for any retry of the same occurrence of that work: WorkManager may run it again
 * after the process died, even after the worker returned and before WorkManager wrote that down, and possibly days
 * later. Two stages: [sent], written once the run has its chat and before its prompt goes out, then [write] with how
 * it ended. A retry that finds either never sends the prompt again (docs/design/scheduled-runs.md, "Between the answer
 * and WorkManager's record"). The task row can't tell: a quiet run after an unread result changes no column of it
 * (#673), and the run marker is released when the worker returns. One small file per work, in no-backup storage.
 *
 * A record outlives its worker: it goes when the next occurrence of the same work starts ([clear], from the worker's
 * first attempt), when the run was turned off or deleted, or [KEEP_MS] after it was written.
 */
@Singleton
class RunRecords(private val dir: File, private val clock: () -> Long = System::currentTimeMillis) {
    @Inject constructor(@ApplicationContext context: Context) : this(File(context.noBackupFilesDir, DIR))

    /** Keeps how [workId]'s run ended, and drops what's left of works long gone. */
    @Synchronized
    fun write(workId: String, report: RunReport) {
        save(
            workId,
            buildJsonObject {
                put("stage", ENDED)
                put("outcome", report.outcome.name)
                put("summary", report.summary.take(RunReport.MAX_SUMMARY_CHARS))
                put("noNews", report.noNews)
                put("chat", report.conversationId)
            }.toString(),
        )
    }

    /** [workId]'s run is about to send its prompt in chat [conversationId]: from here on, a retry never sends it again. */
    @Synchronized
    fun sent(workId: String, conversationId: String) {
        save(workId, buildJsonObject { put("stage", SENT); put("chat", conversationId) }.toString())
    }

    /** How [workId]'s run ended, if it got that far; null too while it only [sent] its prompt. */
    @Synchronized
    fun read(workId: String): RunReport? = runCatching {
        val o = Json.parseToJsonElement(file(workId).readText()).jsonObject
        // Records from before the stages were all ended ones.
        if (o["stage"]?.jsonPrimitive?.content == SENT) return null
        val outcome = TaskRunOutcome.entries.first { it.name == o.getValue("outcome").jsonPrimitive.content }
        RunReport(outcome, o.getValue("summary").jsonPrimitive.content, o.getValue("noNews").jsonPrimitive.boolean, o.getValue("chat").jsonPrimitive.content)
    }.getOrNull()

    /** The chat [workId]'s run sent its prompt to, whether or not its end was recorded; null when it has no record. */
    @Synchronized
    fun sentChat(workId: String): String? = runCatching {
        Json.parseToJsonElement(file(workId).readText()).jsonObject.getValue("chat").jsonPrimitive.content
    }.getOrNull()

    /** Nothing of [workId]'s run is to be found any more: a new occurrence of the work starts, or the run was turned off. */
    @Synchronized
    fun clear(workId: String) {
        runCatching { file(workId).delete() }
    }

    /** Writes [json] as [workId]'s record, replacing the file whole. Never throws: a record that can't be kept is lost, as before. */
    private fun save(workId: String, json: String) {
        runCatching {
            dir.mkdirs()
            prune()
            val tmp = File(dir, "${name(workId)}.tmp")
            tmp.writeText(json)
            if (!tmp.renameTo(file(workId))) tmp.delete()
        }
    }

    /** Drops records older than [KEEP_MS]: a phone that was off for days still finds its runs' records when it wakes. */
    private fun prune() {
        runCatching {
            val cutoff = clock() - KEEP_MS
            dir.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { runCatching { it.delete() } }
        }
    }

    private fun file(workId: String) = File(dir, "${name(workId)}.json")

    /** Work ids are UUIDs; anything else is kept to file-name characters. */
    private fun name(workId: String) = workId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(MAX_NAME)

    private companion object {
        const val DIR = "run-records"
        const val MAX_NAME = 100
        const val SENT = "sent"
        const val ENDED = "ended"

        /**
         * Thirty days. WorkManager retries a stopped or killed work whenever the phone lets it, which for a phone left
         * off can be days later; a record must still be there then. They are a few hundred bytes each.
         */
        const val KEEP_MS = 30L * 24 * 60 * 60 * 1000
    }
}
