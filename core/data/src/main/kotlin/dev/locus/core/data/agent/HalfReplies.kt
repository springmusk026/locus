package dev.locus.core.data.agent

import dev.locus.core.data.repository.deleteSaved
import dev.locus.core.data.repository.deletedOn
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Role
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * What a reply had said when it stopped or was started over (docs/design/half-replies.md). For the screen only: it is
 * no message, so it's never sent to the model, searched, exported or counted.
 */
data class HalfReply(
    val text: String,
    /** The message it was written after: it shows only while the chat still ends there ([places]). */
    val after: String,
    /** The same reply is being written again (a retry, a backup model, Continue); false: it stopped, unfinished. */
    val replaced: Boolean = false,
) {
    companion object {
        /** Where a half reply can still show in a chat of [messages]: after its last one, or after the one before Locus's own notes at its end. */
        fun places(messages: List<Message>): Set<String> {
            val places = LinkedHashSet<String>()
            for (message in messages.asReversed()) {
                places += message.id
                if (!isLocusNote(message)) break
            }
            return places
        }

        /** A note Locus added by itself (an undo, a helper's report), which doesn't move the chat on. */
        private fun isLocusNote(message: Message): Boolean =
            ModeNote.isAgentNote(message) || (message.role == Role.USER && message.userText.startsWith("[sub-agent report]"))
    }
}

/** A [HalfReply] as saved. */
@Serializable
internal data class SavedHalfReply(val chatId: String, val after: String, val text: String)

/**
 * Keeps each chat's half-written reply in one small file in no-backup storage, written as [ParkedRuns] writes parked
 * approvals (a temporary file, synced, renamed), so it outlives the process. Every write and delete goes to [writer],
 * which makes the file what [wanted] says by then: a delete is never undone by a write that was asked for before it.
 */
internal class HalfReplies(
    private val dir: File,
    /** Runs the file work. The app passes one background thread, so neither the stream nor a run's end waits for the disk. */
    private val writer: (Runnable) -> Unit = Runnable::run,
    /** Told (title, details), never with any of the text; the app passes the Diagnostics log. */
    private val report: (title: String, details: String) -> Unit = { _, _ -> },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    /** What each chat's file should hold. */
    private val wanted = HashMap<String, SavedHalfReply>()

    /** Deleted chats: a run that ends after its chat went saves nothing. */
    private val gone = HashSet<String>()

    /** True from a failed write until the next one succeeds, so a full disk is reported once. */
    @Volatile private var failing = false

    /**
     * At start-up, before anything runs: what the last process left, by chat. [history] gives a chat's messages, null
     * for one that is gone. What no longer fits its chat, or can't be read, is deleted. A chat [history] fails for is
     * left out, its file kept for the next start.
     */
    suspend fun restore(history: suspend (chatId: String) -> List<Message>?): Map<String, HalfReply> {
        val files = dir.listFiles().orEmpty()
        files.filterNot { it.name.endsWith(SUFFIX) }.forEach { it.delete() }
        return files.filter { it.name.endsWith(SUFFIX) }.mapNotNull { file ->
            val saved = read(file) ?: return@mapNotNull null
            val messages = runCatching { history(saved.chatId) }
                .getOrElse { if (it is CancellationException) throw it else return@mapNotNull null }
            if (saved.after in HalfReply.places(messages.orEmpty())) {
                synchronized(lock) { wanted[saved.chatId] = saved }
                saved.chatId to HalfReply(saved.text, saved.after)
            } else {
                file.delete()
                null
            }
        }.toMap()
    }

    /** One turn of [chatId] on [history], with what the chat [shows] from before. [saved]: false keeps it in memory only. */
    fun turn(chatId: String, history: List<Message>, shows: HalfReply?, saved: Boolean): HalfTurn {
        val fits = shows?.takeIf { it.after in HalfReply.places(history) }
        if (fits == null) drop(chatId)
        return HalfTurn(this, chatId.takeIf { saved }, history.lastOrNull()?.id, fits)
    }

    /** [chatId] needs none any more. */
    fun drop(chatId: String) {
        if (synchronized(lock) { wanted.remove(chatId) } != null) settle(chatId)
    }

    /** Deletes those of deleted chats [chatIds], and keeps none for them from now on; false when a file is still there. */
    suspend fun forget(chatIds: Collection<String>): Boolean {
        synchronized(lock) {
            gone += chatIds
            wanted -= chatIds.toSet()
        }
        return deletedOn(writer) { chatIds.filter(SAFE_ID::matches).map { dir.deleteSaved(it, SUFFIX) }.all { it } }
    }

    internal fun save(half: SavedHalfReply) {
        val news = synchronized(lock) { half.chatId !in gone && wanted.put(half.chatId, half) != half }
        if (news && SAFE_ID.matches(half.chatId)) settle(half.chatId)
    }

    private fun settle(chatId: String) = writer(Runnable { write(chatId, synchronized(lock) { wanted[chatId] }) })

    private fun write(chatId: String, half: SavedHalfReply?) {
        val file = File(dir, chatId + SUFFIX)
        try {
            if (half == null) {
                file.delete()
                return
            }
            dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                out.write(json.encodeToString(SavedHalfReply.serializer(), half).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) throw IOException("Couldn't rename ${tmp.name}")
            failing = false
        } catch (e: IOException) {
            if (!failing) report("A half-written reply couldn't be saved", "Chat $chatId: ${e.javaClass.simpleName}: ${e.message}. It's kept in memory only.")
            failing = true
        }
    }

    /** [file]'s half reply; null, and the file deleted, when it makes no sense. The error's own words may quote the text, so they aren't reported. */
    private fun read(file: File): SavedHalfReply? =
        runCatching { json.decodeFromString(SavedHalfReply.serializer(), readSavedFile(file) ?: return null).also { require(it.chatId + SUFFIX == file.name) } }
            .onFailure {
                file.delete()
                report("A half-written reply couldn't be read", "${file.name} deleted: ${it.javaClass.simpleName}")
            }
            .getOrNull()

    companion object {
        const val DIR = "half-replies"

        /** How long text waits before it's saved, and so the least time between two saves of a chat. */
        const val SAVE_EVERY_MS = 3_000L
        private const val SUFFIX = ".json"
        private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,100}")
    }
}

/**
 * The half-written reply of one turn as it streams, starts over, is stored or stops. [half] is what the chat shows of
 * it beside the live text. Called from the turn's collector and its stream ticker, under the stream's lock, except
 * [save].
 */
internal class HalfTurn(private val store: HalfReplies, private val chatId: String?, private var after: String?, earlier: HalfReply?) {
    var half: HalfReply? = earlier?.copy(replaced = true)
        private set

    /** What the file should get next ([save]); null once it's there. */
    @Volatile private var unsaved: SavedHalfReply? = null

    /** Signalled when there is new text to save; the turn's save ticker takes it [HalfReplies.SAVE_EVERY_MS] later. */
    val waiting = Channel<Unit>(Channel.CONFLATED)

    /** The live text is now [text]. */
    fun streamed(text: String) {
        val best = longest(text)
        // Shorter than what an earlier attempt got to, which the file has already.
        if (chatId == null || best == null || best.text != text) return
        synchronized(this) { unsaved = SavedHalfReply(chatId, best.after, text) }
        waiting.trySend(Unit)
    }

    /** Hands what is waiting to the store. */
    fun save() = synchronized(this) {
        unsaved?.let(store::save)
        unsaved = null
    }

    /** The reply starts over after [text]. */
    fun startedOver(text: String) {
        half = longest(text)?.copy(replaced = true)
    }

    /** Message [id] was stored: what streamed before it is in the chat now. */
    fun stored(id: String) {
        synchronized(this) { unsaved = null }
        half = null
        after = id
        chatId?.let(store::drop)
    }

    /** Message [id] was stored without any reply in it: what an earlier attempt said now comes after it. */
    fun movedAfter(id: String) {
        after = id
        val moved = half?.copy(after = id) ?: return
        half = moved
        if (chatId == null) return
        synchronized(this) { unsaved = SavedHalfReply(chatId, id, moved.text) }
        waiting.trySend(Unit)
    }

    /** The turn ended, with [text] streamed and not stored. */
    fun ended(text: String) {
        half = longest(text)?.copy(replaced = false)
        half?.let { h -> if (chatId != null) synchronized(this) { unsaved = SavedHalfReply(chatId, h.after, h.text) } }
        save()
    }

    /** The longer of [text] and the earlier attempt; null when neither has any. */
    private fun longest(text: String): HalfReply? {
        val place = after
        return if (place == null || text.isBlank() || text.length <= half?.text.orEmpty().length) half else HalfReply(text, place)
    }
}
