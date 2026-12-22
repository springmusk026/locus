package dev.locus.feature.chat

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext

/**
 * One staging still in its undo window ([StagedDeletes.saved]): its chats, the wall-clock time its window began or
 * last started again (0 once its commit has begun), and each chat's draft as it was staged, for the commit's check
 * of a draft typed since. A chat with no draft then has no entry.
 */
internal data class SavedBatch(val ids: List<String>, val stagedAt: Long, val drafts: Map<String, String> = emptyMap())

/**
 * The staged chat deletes on disk, so a process that dies in the undo window (the user swipes Locus away) doesn't
 * bring the chats back (docs/design/chat-selection.md, "The undo window"). One small JSON file in no-backup storage,
 * as [dev.locus.core.data.repository.ChatDrafts] keeps drafts: a restored backup never brings back a stale delete.
 * Written whole to a temporary file and renamed over the old one, on [io]. A file that is missing or can't be read
 * means nothing is staged. [now] is the wall clock the window times are on.
 */
@Singleton
class StagedDeleteStore(
    private val file: File,
    private val io: CoroutineContext = Dispatchers.IO,
    internal val now: () -> Long = System::currentTimeMillis,
) {
    @Inject constructor(@ApplicationContext context: Context) : this(File(context.noBackupFilesDir, FILE))

    /** The batches saved last; none when there is no file or it can't be read. */
    internal suspend fun load(): List<SavedBatch> = withContext(io) {
        runCatching<List<SavedBatch>> {
            if (!file.isFile) return@runCatching emptyList()
            val root = Json.parseToJsonElement(file.readText()).jsonObject
            root.getValue(BATCHES).jsonArray.map { element ->
                val o = element.jsonObject
                SavedBatch(
                    ids = o.getValue(IDS).jsonArray.map { it.jsonPrimitive.content },
                    stagedAt = o.getValue(STAGED_AT).jsonPrimitive.long,
                    drafts = o[DRAFTS]?.jsonObject?.mapValues { it.value.jsonPrimitive.content }.orEmpty(),
                )
            }
        }.getOrDefault(emptyList())
    }

    /** Keeps [batches] in place of what was saved; none removes the file. A write that fails leaves the old file. */
    internal suspend fun save(batches: List<SavedBatch>): Unit = withContext(io) {
        synchronized(this@StagedDeleteStore) {
            runCatching {
                if (batches.isEmpty()) {
                    file.delete()
                    return@runCatching
                }
                file.parentFile?.mkdirs()
                val tmp = File(file.path + ".tmp")
                tmp.writeText(encode(batches).toString())
                if (!tmp.renameTo(file)) {
                    file.delete()
                    if (!tmp.renameTo(file)) tmp.delete()
                }
            }
        }
    }

    private fun encode(batches: List<SavedBatch>) = buildJsonObject {
        put(VERSION, 1)
        put(
            BATCHES,
            buildJsonArray {
                batches.forEach { b ->
                    add(
                        buildJsonObject {
                            put(IDS, JsonArray(b.ids.map(::JsonPrimitive)))
                            put(STAGED_AT, b.stagedAt)
                            putJsonObject(DRAFTS) { b.drafts.forEach { (id, text) -> put(id, text) } }
                        },
                    )
                }
            },
        )
    }

    private companion object {
        const val FILE = "staged-deletes.json"
        const val VERSION = "v"
        const val BATCHES = "batches"
        const val IDS = "ids"
        const val STAGED_AT = "stagedAt"
        const val DRAFTS = "drafts"
    }
}
