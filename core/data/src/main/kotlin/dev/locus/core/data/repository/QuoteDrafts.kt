package dev.locus.core.data.repository

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.model.QuotedPassage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The passages each chat's composer has quoted and not sent yet (docs/design/quote-reply.md, "Drafts"): part of the
 * chat's draft, beside [ChatDrafts]'s text. One small JSON file per chat in no-backup storage, written on one thread
 * in order, so they outlive leaving the chat and the process being killed, with no database change; a restored
 * backup never brings back stale ones. A temporary chat's stay in memory. A file that can't be read holds none.
 *
 * [dir] null keeps every chat's in memory (tests).
 */
@Singleton
class QuoteDrafts(
    private val dir: File?,
    private val writer: Executor = Executor { it.run() },
) {
    @Inject constructor(@ApplicationContext context: Context) : this(
        File(context.noBackupFilesDir, DIR),
        Executors.newSingleThreadExecutor { r -> Thread(r, "locus-quote-drafts").apply { isDaemon = true } }::execute,
    )

    private val _quotes = MutableStateFlow<Map<String, List<QuotedPassage>>>(emptyMap())
    private val loaded = lazy { load() }

    /** Every chat's waiting quotes, by chat id; a chat with none isn't in it. */
    val quotes: StateFlow<Map<String, List<QuotedPassage>>>
        get() {
            loaded.value
            return _quotes.asStateFlow()
        }

    /** [chatId]'s waiting quotes, oldest first; empty for none. */
    fun get(chatId: String): List<QuotedPassage> {
        loaded.value
        return _quotes.value[chatId].orEmpty()
    }

    /** [chatId]'s waiting quotes as they change. */
    fun of(chatId: String): Flow<List<QuotedPassage>> = quotes.map { it[chatId].orEmpty() }.distinctUntilChanged()

    /** Whether [chatId] has quotes waiting: its draft isn't empty. */
    fun has(chatId: String): Boolean = get(chatId).isNotEmpty()

    /** Keeps [list] as [chatId]'s quotes (on disk unless [inMemory]); an empty list drops them. */
    fun set(chatId: String, list: List<QuotedPassage>, inMemory: Boolean = false) {
        loaded.value
        _quotes.update { if (list.isEmpty()) it - chatId else it + (chatId to list) }
        if (!inMemory) write(chatId, list)
    }

    /** Changes [chatId]'s quotes with [change], atomically against other changes; returns them as they are then. */
    fun update(chatId: String, inMemory: Boolean = false, change: (List<QuotedPassage>) -> List<QuotedPassage>): List<QuotedPassage> {
        loaded.value
        var now: List<QuotedPassage> = emptyList()
        _quotes.update { all ->
            now = change(all[chatId].orEmpty())
            if (now.isEmpty()) all - chatId else all + (chatId to now)
        }
        if (!inMemory) write(chatId, now)
        return now
    }

    /** Drops [chatId]'s quotes (sent, or the chat deleted). */
    fun clear(chatId: String) = set(chatId, emptyList())

    /** [clear] for deleted chats [chatIds], returning once their files are gone; false when one still is there. */
    suspend fun forget(chatIds: Collection<String>): Boolean {
        loaded.value
        _quotes.update { it - chatIds.toSet() }
        val dir = dir ?: return true
        return deletedOn(writer::execute) { chatIds.filter(SAFE_ID::matches).map { dir.deleteSaved(it, SUFFIX) }.all { it } }
    }

    private fun load() {
        val files = dir?.listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) }.orEmpty()
        val saved = files.mapNotNull { f ->
            // A damaged or unreadable file holds no quotes; it's replaced at the next change.
            runCatching { f.name.removeSuffix(SUFFIX) to json.decodeFromString(serializer, f.readText()) }.getOrNull()?.takeIf { it.second.isNotEmpty() }
        }.toMap()
        // Anything set before the files were read wins.
        _quotes.update { saved + it }
    }

    private fun write(chatId: String, list: List<QuotedPassage>) {
        val dir = dir ?: return
        // Chat ids are UUIDs; anything else never becomes a path.
        if (!SAFE_ID.matches(chatId)) return
        val text = if (list.isEmpty()) null else json.encodeToString(serializer, list)
        writer.execute {
            runCatching {
                val file = File(dir, chatId + SUFFIX)
                if (text == null) {
                    file.delete()
                    return@runCatching
                }
                dir.mkdirs()
                val tmp = File(dir, "$chatId$SUFFIX.tmp")
                // Flushed before the rename, so a power cut leaves the old file or the new one, never half of one.
                FileOutputStream(tmp).use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                // Replaces the old file in one step; if it can't, the old one stays rather than neither.
                if (!tmp.renameTo(file)) tmp.delete()
            }
        }
    }

    companion object {
        const val DIR = "quote-drafts"
        private const val SUFFIX = ".json"
        private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,100}")
        private val json = Json { ignoreUnknownKeys = true }
        private val serializer = ListSerializer(QuotedPassage.serializer())

        /**
         * What a chat's draft is for checks that compare drafts ([ChatDrafts]'s text, then its quotes' ids): equal while
         * neither changed, null when there's neither, so a chat holding only quotes holds a draft.
         */
        fun draftKey(text: String?, quotes: List<QuotedPassage>): String? {
            if (quotes.isEmpty()) return text
            return text.orEmpty() + "\u0000" + quotes.joinToString(",") { it.id }
        }
    }
}
