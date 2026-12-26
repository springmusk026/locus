package dev.locus.core.data.agent

import dev.locus.core.data.repository.deleteSaved
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.time.Duration.Companion.days

/**
 * A finished background helper's report nobody has collected yet, as saved (#857): whose it is ([agentId], [chatId],
 * the parent chat), how it ended ([status], [dev.locus.core.model.SubagentStatus.wire]), the [report] as the parent
 * reads it (wrapped), and when it finished. [messageId] is the chat message being written with it, once delivery
 * began: a restart that finds that message knows it arrived. [collectedBy] likewise names the tool call it went out in.
 */
@Serializable
internal data class SavedHelperReport(
    val agentId: String,
    val chatId: String,
    val status: String,
    val report: String,
    val finishedAt: Long,
    val messageId: String? = null,
    /** The parent's call (`agent_wait`, `agent_status`, `agent_cancel`) that handed the report out, once one did. */
    val collectedBy: String? = null,
)

/**
 * One small JSON file per helper in no-backup storage (`helper-reports/<agentId>.json`), written atomically as
 * [ParkedRuns] writes parked approvals: a temp file, synced, renamed over the old one. No database change, and never
 * in a backup. A file whose content makes no sense is set aside as `.corrupt`; it can't say whose it is, so it goes with
 * its helper's report when that is deleted, or a week later ([sweep]).
 */
internal class HelperReportFiles(
    private val dir: File,
    /** Told (title, details) when a report can't be saved or read; the app passes the Diagnostics log. */
    private val report: (title: String, details: String) -> Unit = { _, _ -> },
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** True from a failed write until the next one succeeds, so a full disk is reported once. */
    @Volatile private var failing = false

    /** Saves [record], replacing its helper's earlier one; false when it couldn't be (reported once per streak). */
    @Synchronized
    fun write(record: SavedHelperReport): Boolean {
        val file = fileOf(record.agentId) ?: return false
        return try {
            dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                out.write(json.encodeToString(SavedHelperReport.serializer(), record).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) throw IOException("Couldn't rename ${tmp.name} to ${file.name}")
            failing = false
            true
        } catch (e: IOException) {
            if (!failing) {
                failing = true
                report("A helper's report couldn't be saved", "Helper ${record.agentId}: ${e.javaClass.simpleName}: ${e.message}. It's kept in memory only.")
            }
            false
        }
    }

    /** Every saved report; unreadable files are set aside and reported, and the rest still load. */
    fun load(): List<SavedHelperReport> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) }.orEmpty().mapNotNull { file ->
            val text = try {
                readSavedFile(file) ?: return@mapNotNull null
            } catch (e: IOException) {
                report("A helper's report couldn't be read", "${file.name} left in place: ${e.javaClass.simpleName}: ${e.message}")
                return@mapNotNull null
            }
            runCatching { json.decodeFromString(SavedHelperReport.serializer(), text) }
                .onFailure { setAside(file, it) }
                .getOrNull()
                ?.takeIf { it.agentId == file.name.removeSuffix(SUFFIX) }
        }

    /** Deletes the report with the temporary or set-aside copy beside it; false when one is still there. */
    @Synchronized
    fun delete(agentId: String): Boolean = !SAFE_ID.matches(agentId) || dir.deleteSaved(agentId, SUFFIX)

    /** At start-up: deletes what no report leads to any more, set-aside files and those of a write that was cut off, once older than [KEEP_LEFT_MS]. */
    @Synchronized
    fun sweep(now: Long = System.currentTimeMillis()) {
        dir.listFiles { f -> f.isFile && LEFT_OVER.any(f.name::endsWith) && now - f.lastModified() > KEEP_LEFT_MS }.orEmpty().forEach { it.delete() }
    }

    private fun fileOf(agentId: String): File? = if (SAFE_ID.matches(agentId)) File(dir, agentId + SUFFIX) else null

    private fun setAside(file: File, cause: Throwable) {
        val kept = File(file.parentFile, file.name + ".corrupt")
        val moved = runCatching { file.renameTo(kept) }.getOrDefault(false)
        // Its week starts now, not when the report was written.
        if (moved) kept.setLastModified(System.currentTimeMillis())
        report("A helper's report couldn't be read", "${file.name} ${if (moved) "kept as ${kept.name}" else "left in place"}: ${cause.javaClass.simpleName}: ${cause.message}")
    }

    private companion object {
        const val SUFFIX = ".json"
        val LEFT_OVER = listOf("$SUFFIX.tmp", "$SUFFIX.corrupt")
        val KEEP_LEFT_MS = 7.days.inWholeMilliseconds
        val SAFE_ID = Regex("[A-Za-z0-9_-]{1,100}")
    }
}
