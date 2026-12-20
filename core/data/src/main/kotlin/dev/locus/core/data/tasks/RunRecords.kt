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
 * What a run recorded, kept by its work id from the moment it is recorded until its worker has released the task.
 * A retry of the same work (Android stopped it after it recorded, or the process died before it released) reads it:
 * the task row can't tell, since a quiet run after an unread result changes no column of it (#673). One small file
 * per work, in no-backup storage, next to the run marker in the task row, which can't hold it without a schema change.
 */
@Singleton
class RunRecords(private val dir: File) {
    @Inject constructor(@ApplicationContext context: Context) : this(File(context.noBackupFilesDir, DIR))

    /** Keeps [report] for [workId], and drops what's left of works long gone. */
    @Synchronized
    fun write(workId: String, report: RunReport) {
        runCatching {
            dir.mkdirs()
            val cutoff = System.currentTimeMillis() - ScheduledRun.MARKER_STALE.inWholeMilliseconds * KEEP_FACTOR
            dir.listFiles()?.filter { it.lastModified() < cutoff }?.forEach(File::delete)
            val json = buildJsonObject {
                put("outcome", report.outcome.name)
                put("summary", report.summary.take(RunReport.MAX_SUMMARY_CHARS))
                put("noNews", report.noNews)
                put("chat", report.conversationId)
            }
            val tmp = File(dir, "${name(workId)}.tmp")
            tmp.writeText(json.toString())
            if (!tmp.renameTo(file(workId))) tmp.delete()
        }
    }

    /** What [workId]'s run recorded, if it got that far and its worker hasn't released the task since. */
    @Synchronized
    fun read(workId: String): RunReport? = runCatching {
        val o = Json.parseToJsonElement(file(workId).readText()).jsonObject
        val outcome = TaskRunOutcome.entries.first { it.name == o.getValue("outcome").jsonPrimitive.content }
        RunReport(outcome, o.getValue("summary").jsonPrimitive.content, o.getValue("noNews").jsonPrimitive.boolean, o.getValue("chat").jsonPrimitive.content)
    }.getOrNull()

    /** [workId]'s run has released the task: nothing of it is left to find. */
    @Synchronized
    fun clear(workId: String) {
        file(workId).delete()
    }

    private fun file(workId: String) = File(dir, "${name(workId)}.json")

    /** Work ids are UUIDs; anything else is kept to file-name characters. */
    private fun name(workId: String) = workId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(MAX_NAME)

    private companion object {
        const val DIR = "run-records"
        const val MAX_NAME = 100

        /** A record outlives any retry of its work by far: no worker is retried after its marker went stale. */
        const val KEEP_FACTOR = 96
    }
}
