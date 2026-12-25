package dev.locus.core.data.agent

import dev.locus.core.model.Part
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import dev.locus.core.data.repository.deleteSaved
import dev.locus.core.data.repository.deletedOn
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** A message the user sent while the agent was working, waiting for the next step boundary. */
@Serializable
data class QueuedMessage(
    /** Also the id of the chat message it becomes, so a restart can tell whether it was already added. */
    val id: String,
    val text: String,
    val attachments: List<Part.Attachment> = emptyList(),
    val createdAt: Long,
    /**
     * A [dev.locus.core.model.ModeNote] that rides on it, such as [dev.locus.core.model.ModeNote.telegram]
     * for a message from the Telegram bot, so it stays marked (and the run tainted) once it joins.
     */
    val note: String? = null,
    /**
     * Outside text Locus adds to the message for the model, already marked ([dev.locus.core.model.ModeNote.result]
     * wraps it when it joins): an element the user picked in the browser. Never counts as the user's typing.
     */
    val result: String? = null,
    /**
     * Passages of earlier replies the user quoted with it (docs/design/quote-reply.md): they join as one more result
     * part ([dev.locus.core.agent.QuotedReplies.forModel]). Null, like a queue written before quotes existed, for none.
     */
    val quotes: List<dev.locus.core.model.QuotedPassage>? = null,
)

/**
 * Messages queued per chat (steer and queue), kept in one small JSON file per chat so they survive the
 * app being killed, with no database change. The files live in no-backup storage: a restored backup
 * brings back chats, never a stale queue.
 *
 * [take] hands messages over for sending; they stay on disk ("in flight") until [delivered] confirms
 * each one was added to the chat, and [restore] puts back any that weren't (the run was cancelled
 * first). After a crash between the two, [load] brings them back and the runner drops the ones the chat
 * already has ([dropDelivered]).
 *
 * A chat's saved file is never replaced before its messages were read back into memory (#857): something
 * queued before [load] has run (a message sent while Locus starts) first merges the file in, on the writer's
 * thread, so the saved messages stay, before the new ones. Every message has a place in one order, its
 * [ticket]: saved ones come before all of this process's, and a send that started before a message was queued
 * goes before it ([take] with `before`).
 */
class MessageQueue(
    private val dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Runs file writes. The app passes a single background thread, so the UI never waits on the disk and
     * writes land in order; each write saves the chat's queue as it is when it runs. Tests write directly.
     */
    private val writer: (Runnable) -> Unit = Runnable::run,
    /**
     * Told (title, details) when the queue can't be saved or a saved file can't be read. The app passes
     * the Diagnostics log; the default drops it.
     */
    private val report: (title: String, details: String) -> Unit = { _, _ -> },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(QueuedMessage.serializer())
    private val lock = Any()

    private val _queued = MutableStateFlow<Map<String, List<QueuedMessage>>>(emptyMap())

    /** Waiting messages per chat, oldest first (in-flight ones are no longer shown). */
    val queued: StateFlow<Map<String, List<QueuedMessage>>> = _queued.asStateFlow()

    private val inFlight = mutableMapOf<String, List<QueuedMessage>>()

    /** Each message's place in the order ([ticket]), by id, while it waits or is in flight; a saved one has none (0). */
    private val tickets = mutableMapOf<String, Long>()
    private val nextTicket = AtomicLong(1)

    /** Chats whose saved file was read into memory (or found missing): only from then on may a write replace it. */
    private val merged = mutableSetOf<String>()

    /** Chats discarded ([clear]) before their saved file was read: its messages are dropped when it is. */
    private val discarded = mutableSetOf<String>()

    /** Chats whose saved file held messages, for [load] to return, so the runner drops those already in the chat. */
    private val restored = mutableSetOf<String>()

    /**
     * Reads every chat's saved queue; call once at start, off the main thread. A chat whose file a write already
     * read in isn't read again (a message cancelled meanwhile stays cancelled). Anything queued in this process
     * before it ran is kept after the saved messages. Returns the chats that had saved messages and still have some.
     */
    fun load(): Set<String> {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) }.orEmpty()
        for (file in files) {
            val chat = file.name.removeSuffix(SUFFIX)
            if (synchronized(lock) { chat in merged }) continue
            // A file holding an empty list is just an old, finished queue: the write after the merge removes it.
            read(file)?.let { saved -> if (merge(chat, saved)) persist(chat) }
        }
        return synchronized(lock) { restored.filterTo(HashSet()) { has(it) } }
    }

    fun get(chatId: String): List<QueuedMessage> = _queued.value[chatId].orEmpty()

    fun has(chatId: String): Boolean = get(chatId).isNotEmpty()

    /** Whether a message queued after [ticket] was taken waits: one sent since then, not one saved before a restart. */
    fun hasSince(chatId: String, ticket: Long): Boolean = synchronized(lock) { get(chatId).any { ticketOf(it) > ticket } }

    /** A new place in the order, after every message queued so far: what a send takes when it starts. */
    fun ticket(): Long = nextTicket.getAndIncrement()

    /** Queues a message at [ticket]'s place (a new one, after all others, when null). */
    fun add(
        chatId: String,
        text: String,
        attachments: List<Part.Attachment> = emptyList(),
        note: String? = null,
        result: String? = null,
        quotes: List<dev.locus.core.model.QuotedPassage> = emptyList(),
        ticket: Long? = null,
    ): QueuedMessage = synchronized(lock) {
        val message = QueuedMessage(UUID.randomUUID().toString(), text, attachments, clock(), note, result, quotes.ifEmpty { null })
        tickets[message.id] = ticket ?: nextTicket.getAndIncrement()
        set(chatId, ordered(get(chatId) + message))
        message
    }

    /** Changes a waiting message's text; false when it was already sent (or removed). */
    fun edit(chatId: String, id: String, text: String): Boolean = synchronized(lock) {
        val list = get(chatId)
        if (text.isBlank() || list.none { it.id == id }) return false
        set(chatId, list.map { if (it.id == id) it.copy(text = text.trim()) else it })
        true
    }

    /** Cancels a waiting message; false when it was already sent. */
    fun remove(chatId: String, id: String): Boolean = synchronized(lock) {
        val list = get(chatId)
        if (list.none { it.id == id }) return false
        tickets -= id
        set(chatId, list.filterNot { it.id == id })
        true
    }

    /** Drops the chat's queue, saved messages not read back yet included. */
    fun clear(chatId: String) = synchronized(lock) {
        (inFlight.remove(chatId).orEmpty() + get(chatId)).forEach { tickets -= it.id }
        if (chatId !in merged) discarded += chatId
        set(chatId, emptyList())
    }

    /** [clear] for deleted chats [chatIds], returning once their files are gone; false when one still is there. */
    suspend fun forget(chatIds: Collection<String>): Boolean {
        chatIds.forEach(::clear)
        return deletedOn(writer) { chatIds.filter(SAFE_ID::matches).map { dir.deleteSaved(it, SUFFIX) }.all { it } }
    }

    /** Hands over the waiting messages older than [before] (every one by default), oldest first. They stay saved until [delivered]. */
    fun take(chatId: String, before: Long = Long.MAX_VALUE): List<QueuedMessage> = synchronized(lock) {
        val (taken, left) = get(chatId).partition { ticketOf(it) < before }
        if (taken.isEmpty()) return emptyList()
        inFlight[chatId] = inFlight[chatId].orEmpty() + taken
        set(chatId, left)
        taken
    }

    /** Message [id] is now in the chat: forget it. */
    fun delivered(chatId: String, id: String) = synchronized(lock) {
        val flying = inFlight[chatId] ?: return
        if (flying.none { it.id == id }) return
        inFlight[chatId] = flying.filterNot { it.id == id }
        tickets -= id
        persist(chatId)
    }

    /** Whether messages were handed over ([take]) and not confirmed yet ([delivered]). */
    fun hasTaken(chatId: String): Boolean = synchronized(lock) { inFlight[chatId].orEmpty().isNotEmpty() }

    /**
     * Puts taken messages that never reached the chat back in the queue, in their places (before what came after them).
     * Those of [inChat] did reach it, just as the run was stopped, and are forgotten as [delivered] would.
     */
    fun restore(chatId: String, inChat: Set<String> = emptySet()) = synchronized(lock) {
        val flying = inFlight.remove(chatId).orEmpty()
        if (flying.isNotEmpty()) set(chatId, ordered(flying.filterNot { it.id in inChat } + get(chatId)))
    }

    /** After a restart: forgets messages the chat already has (added just before the app died). */
    fun dropDelivered(chatId: String, inChat: Set<String>) = synchronized(lock) {
        val list = get(chatId)
        if (list.any { it.id in inChat }) set(chatId, list.filterNot { it.id in inChat })
    }

    private fun ticketOf(message: QueuedMessage): Long = tickets[message.id] ?: 0L

    /** [list] in the order of the messages' tickets; saved ones (no ticket) keep their order, first. */
    private fun ordered(list: List<QueuedMessage>): List<QueuedMessage> = list.sortedBy(::ticketOf)

    private fun set(chatId: String, list: List<QueuedMessage>) {
        _queued.value = if (list.isEmpty()) _queued.value - chatId else _queued.value + (chatId to list)
        persist(chatId)
    }

    /**
     * Puts [chatId]'s [saved] messages (its file's) before the ones in memory, once: false when that was done already.
     * Dropped instead when the chat was discarded first.
     */
    private fun merge(chatId: String, saved: List<QueuedMessage>): Boolean = synchronized(lock) {
        if (!merged.add(chatId)) return false
        val flying = inFlight[chatId].orEmpty()
        val mine = get(chatId)
        val older = if (discarded.remove(chatId)) emptyList() else saved.filter { s -> (flying + mine).none { it.id == s.id } }
        if (older.isNotEmpty()) {
            restored += chatId
            _queued.value = _queued.value + (chatId to older + mine)
        }
        true
    }

    /** Saves the chat's waiting and in-flight messages on the writer, as they are when it writes. */
    private fun persist(chatId: String) {
        writer(Runnable { flush(chatId) })
    }

    /**
     * Writes [chatId]'s queue atomically (a temp file renamed over the old one). Before its saved file was read back,
     * it reads it first, outside the lock, and merges it in: a write never loses what an earlier process saved.
     */
    private fun flush(chatId: String) {
        // Chat ids are UUIDs; anything else never becomes a path.
        if (!SAFE_ID.matches(chatId)) return
        val file = File(dir, chatId + SUFFIX)
        if (synchronized(lock) { chatId !in merged }) {
            // Unreadable and still in place (it couldn't be set aside): never written over.
            merge(chatId, read(file) ?: return)
        }
        write(file, chatId, synchronized(lock) { inFlight[chatId].orEmpty() + get(chatId) })
    }

    /** A saved queue file's messages (none when there's no file); null when it couldn't be read and is still there. */
    private fun read(file: File): List<QueuedMessage>? {
        val text = try {
            readSavedFile(file)
        } catch (e: IOException) {
            report("Queued messages couldn't be read", "${file.name} left in place: ${e.javaClass.simpleName}: ${e.message}")
            return null
        }
        return if (text == null) emptyList() else runCatching { json.decodeFromString(serializer, text) }
            .getOrElse { if (setAside(file, it)) emptyList() else null }
    }

    private fun write(file: File, chatId: String, all: List<QueuedMessage>) {
        try {
            if (all.isEmpty()) {
                file.delete()
                return
            }
            dir.mkdirs()
            val tmp = File(dir, "$chatId$SUFFIX.tmp")
            // Flushed to the disk before the rename, so a power cut leaves the old file or the new one,
            // never an empty one. Renaming over the old file is atomic; there is no delete-then-rename.
            FileOutputStream(tmp).use { out ->
                out.write(json.encodeToString(serializer, all).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) throw IOException("Couldn't rename ${tmp.name} to ${file.name}")
            failing = false
        } catch (e: Exception) {
            // Once per streak of failures, so a full disk doesn't fill the log with one entry per message.
            if (!failing) {
                failing = true
                report("Queued messages couldn't be saved", "Chat $chatId, ${all.size} message(s) in memory only: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /** Keeps an unreadable queue file as `<chat>.json.corrupt` (never deleted) and says so; false when it couldn't be moved. */
    private fun setAside(file: File, cause: Throwable): Boolean {
        val kept = File(file.parentFile, file.name + CORRUPT)
        val moved = runCatching { file.renameTo(kept) }.getOrDefault(false)
        val where = if (moved) "kept as ${kept.name}" else "left as ${file.name}; it couldn't be renamed"
        report("Queued messages couldn't be read", "${file.name} $where: ${cause.javaClass.simpleName}: ${cause.message}")
        return moved
    }

    /** True from a failed write until the next one succeeds. Only the writer's thread touches it. */
    @Volatile private var failing = false

    companion object {
        private const val SUFFIX = ".json"
        private const val CORRUPT = ".corrupt"
        private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,100}")
    }
}

/**
 * The chat message a queued one becomes, built as a typed message is (see
 * [dev.locus.core.data.repository.ConversationRepository.appendUserMessage]): attachments, the text, and
 * the plan-mode note while plan mode is on, and the passages quoted with it. It keeps the queued id.
 */
internal fun QueuedMessage.toChatMessage(chatId: String, planMode: Boolean, midTask: Boolean = false, now: Long = System.currentTimeMillis()): dev.locus.core.model.Message {
    val parts = attachments + listOfNotNull(
        Part.Text(text).takeIf { text.isNotBlank() },
        result?.let { Part.Text(dev.locus.core.model.ModeNote.result(it)) },
        quotes?.let(dev.locus.core.agent.QuotedReplies::forModel)?.let { Part.Text(dev.locus.core.model.ModeNote.result(it)) },
        // Joining a running task at a step boundary: a hidden note says how to treat it (see ModeNote.MID_TASK).
        dev.locus.core.model.ModeNote.MID_TASK.takeIf { midTask }?.let { Part.Text(dev.locus.core.model.ModeNote.wrap(it)) },
        dev.locus.core.model.ModeNote.PLAN_MODE.takeIf { planMode }?.let { Part.Text(dev.locus.core.model.ModeNote.wrap(it)) },
        note?.let { Part.Text(dev.locus.core.model.ModeNote.wrap(it)) },
    )
    return dev.locus.core.model.Message(id, chatId, dev.locus.core.model.Role.USER, parts, now)
}
