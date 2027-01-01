package dev.locus.core.data.tasks

import android.content.Context
import android.content.SharedPreferences
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.ToolException
import dev.locus.core.data.outbox.OutboxPolicy
import dev.locus.core.model.FollowUp
import dev.locus.core.model.FollowUpState
import dev.locus.core.model.FollowUps
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** The clock side of follow-ups: one run of each at its time. */
interface FollowUpWork {
    /** Runs follow-up [id] once, [delayMillis] from now. With [keep], one already waiting stays as it is. */
    fun schedule(id: String, delayMillis: Long, keep: Boolean = false)

    fun cancel(id: String)
}

/** Follow-ups that never run (tests, previews). */
object NoFollowUpWork : FollowUpWork {
    override fun schedule(id: String, delayMillis: Long, keep: Boolean) = Unit
    override fun cancel(id: String) = Unit
}

/** [FollowUpWork] on WorkManager, under Run now's constraint: a network. */
internal class WorkManagerFollowUpWork(private val context: Context) : FollowUpWork {
    override fun schedule(id: String, delayMillis: Long, keep: Boolean) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            workName(id),
            // Appended, so a run that puts itself off enqueues the next one without cancelling itself.
            if (keep) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<FollowUpWorker>()
                .setInputData(workDataOf(FollowUpWorker.KEY_ID to id))
                .setInitialDelay(delayMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .setConstraints(TaskConstraints.runNow())
                .build(),
        )
    }

    override fun cancel(id: String) {
        WorkManager.getInstance(context).cancelUniqueWork(workName(id))
    }

    private fun workName(id: String) = "follow-up-$id"
}

/** What [FollowUpPlans] keeps. [agreed]: the user has allowed a follow-up on this phone once, which the first one always asks for. */
@Serializable
data class StoredFollowUps(val agreed: Boolean = false, val list: List<FollowUp> = emptyList()) {
    fun updated(f: FollowUp) = copy(list = list.map { if (it.id == f.id) f else it })
}

/** What the chat a follow-up is set in says about it. */
class FollowUpChat(
    /** The outside content it had read ([FollowUp.outsideSources]). */
    val outsideSources: List<String> = emptyList(),
    /** Its follow-ups that wait on another branch ([onOtherBranches]). */
    val elsewhere: Set<String> = emptySet(),
)

/** One small preferences file; a null [prefs] keeps everything in memory (tests). Read at first use, on the caller's thread. */
internal class FollowUpFile(private val prefs: Lazy<SharedPreferences?>) {
    private val state = lazy { MutableStateFlow(load()) }

    val now: StateFlow<StoredFollowUps> get() = state.value

    /** [now] when that reads no file: it was read before, or there is none. Null otherwise. */
    val loaded: StoredFollowUps? get() = if (state.isInitialized() || (prefs.isInitialized() && prefs.value == null)) now.value else null

    fun write(stored: StoredFollowUps) {
        // Committed, not applied: a run is marked as running before it is sent, so it is never sent twice.
        prefs.value?.edit()?.putString(KEY, JSON.encodeToString(StoredFollowUps.serializer(), stored))?.commit()
        state.value.value = stored
    }

    private fun load(): StoredFollowUps =
        prefs.value?.getString(KEY, null)?.let { runCatching { JSON.decodeFromString(StoredFollowUps.serializer(), it) }.getOrNull() } ?: StoredFollowUps()

    companion object {
        const val FILE = "follow_ups"
        private const val KEY = "follow_ups"
        private val JSON = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    }
}

/**
 * The follow-ups the agent set (docs/design/scheduled-runs.md, "Follow-ups") and the rules for setting one. Without a
 * database column: one small preferences file like [TaskDraftMarks], which a backup leaves out, so a restored phone
 * starts no run nobody there agreed to and its first follow-up asks again.
 *
 * Nothing is read until the first use, and every change is written before the call returns: call it off the main thread.
 */
@Singleton
class FollowUpPlans internal constructor(
    private val file: FollowUpFile,
    private val work: FollowUpWork,
    private val clock: () -> Long,
    private val zone: () -> ZoneId,
) {
    constructor(prefs: SharedPreferences?, work: FollowUpWork, clock: () -> Long = System::currentTimeMillis, zone: () -> ZoneId = ZoneId::systemDefault) : this(FollowUpFile(lazyOf(prefs)), work, clock, zone)

    @Inject constructor(@ApplicationContext context: Context) : this(
        FollowUpFile(lazy { context.applicationContext.getSharedPreferences(FollowUpFile.FILE, Context.MODE_PRIVATE) }),
        WorkManagerFollowUpWork(context.applicationContext),
        System::currentTimeMillis,
        ZoneId::systemDefault,
    )

    val now: StoredFollowUps get() = file.now.value

    /** [now] as it changes. Cold: the file is read when this is collected. */
    val changes: Flow<StoredFollowUps> = flow { emitAll(file.now) }

    /** When a follow-up asked for at [at] runs: then, or when the quiet hours it falls in end. */
    fun timeFor(at: Long): Long = OutboxPolicy.quietUntil(FollowUps.QUIET, at, zone()) ?: at

    /**
     * Why chat [conversationId] can't have a follow-up at [at] now, for the model; null when it can. With [answered] the
     * user has said yes: that took its time, so [at] may be near by now, or a little past. [elsewhere]: the chat's
     * follow-ups that wait on another branch of it ([onOtherBranches]), which take no place on this one.
     */
    fun problem(conversationId: String, at: Long, answered: Boolean = false, elsewhere: Set<String> = emptySet()): String? {
        val today = day(clock())
        val list = now.list
        return when {
            !answered && at < clock() + MIN_AHEAD_MS -> "A follow-up is at least ${MIN_AHEAD_MS / MINUTE_MS} minutes ahead."
            at < clock() - MAX_WAITED_MS -> "The time you gave has passed by now. Set the follow-up again for a later one if it's still worth it."
            at > clock() + MAX_AHEAD_MS -> "A follow-up is at most ${MAX_AHEAD_MS / DAY_MS} days ahead. For something later, suggest a reminder or a scheduled task."
            list.any { it.conversationId == conversationId && it.open && !(it.waiting && it.id in elsewhere) } -> "This chat already has a follow-up waiting, and only one can. The user can cancel it on its card in the chat or in Tasks."
            list.count { day(it.createdAt) == today } >= FollowUps.MAX_PER_DAY -> "That's enough follow-ups for today: Locus sets at most ${FollowUps.MAX_PER_DAY} a day, in all chats together."
            else -> null
        }
    }

    /**
     * Sets a follow-up in [conversationId], which the user agreed to; one whose time came while they were asked runs as
     * soon as the chat is free. Throws [ToolException] when it can't be set.
     */
    @Synchronized
    fun add(conversationId: String, at: Long, reason: String, check: String, chat: FollowUpChat = FollowUpChat()): FollowUp {
        problem(conversationId, at, answered = true, chat.elsewhere)?.let { throw ToolException(it) }
        val time = timeFor(at.coerceAtLeast(clock()))
        val added = FollowUp(UUID.randomUUID().toString(), conversationId, time, reason, check, createdAt = clock(), outsideSources = chat.outsideSources)
        file.write(StoredFollowUps(agreed = true, list = now.list.kept(clock()) + added))
        work.schedule(added.id, added.at - clock())
        return added
    }

    /** Takes back follow-up [id] while it waits; returns it as it was, or null when it is no longer waiting. */
    @Synchronized
    fun cancel(id: String): FollowUp? {
        val was = move(id, from = FollowUpState.WAITING, to = FollowUpState.CANCELLED) ?: return null
        work.cancel(id)
        return was
    }

    /** The Undo after [cancel]. False when the chat has got another one since; one it already had waits on another branch. */
    @Synchronized
    fun restore(id: String): Boolean {
        val was = now.list.firstOrNull { it.id == id }
        val taken = now.list.any { it.open && it.conversationId == was?.conversationId && it.createdAt >= (was?.endedAt ?: 0) }
        val back = (if (!taken) move(id, from = FollowUpState.CANCELLED, to = FollowUpState.WAITING) else null) ?: return false
        work.schedule(id, back.at - clock())
        return true
    }

    /** Moves [id] on, written before it returns; the follow-up as it was, or null when it isn't in [from] (any more). */
    @Synchronized
    fun move(id: String, from: FollowUpState, to: FollowUpState): FollowUp? {
        val was = now.list.firstOrNull { it.id == id && it.state == from } ?: return null
        val moved = was.copy(state = to)
        file.write(now.updated(moved.copy(endedAt = clock().takeUnless { moved.open })))
        return was
    }

    /** [id], waiting, tries again [delayMillis] from now: its chat was busy, the phone hot, or the hour quiet. */
    fun putOff(id: String, delayMillis: Long) = work.schedule(id, delayMillis)

    /** Whether [forget] may have something to do for [conversationIds]; known without reading the file once it was read, so safe on any thread. */
    fun mayHave(conversationIds: Collection<String>): Boolean = file.loaded?.list?.any { it.conversationId in conversationIds } ?: true

    /** Deleted chats' follow-ups go with them, and never run. */
    @Synchronized
    fun forget(conversationIds: Collection<String>) {
        val (gone, kept) = now.list.partition { it.conversationId in conversationIds }
        if (gone.isEmpty()) return
        file.write(now.copy(list = kept))
        gone.filter { it.open }.forEach { work.cancel(it.id) }
    }

    /** At app start: one that was stored without its work (the process died in between) gets it. */
    fun rescheduleAll() = now.list.filter { it.waiting }.forEach { work.schedule(it.id, it.at - clock(), keep = true) }

    private fun day(millis: Long) = Instant.ofEpochMilli(millis).atZone(zone()).toLocalDate()

    companion object {
        private const val MINUTE_MS = 60_000L
        private const val DAY_MS = 24 * 60 * MINUTE_MS

        const val MIN_AHEAD_MS = 10 * MINUTE_MS
        const val MAX_AHEAD_MS = 14 * DAY_MS

        /** How long past its time the user's yes still sets one. */
        private const val MAX_WAITED_MS = 60 * MINUTE_MS
    }
}

/** Without those that ended long ago: an ended one is only kept for its card in the chat. */
private fun List<FollowUp>.kept(now: Long) = filter { f -> f.endedAt.let { it == null || it > now - KEEP_ENDED_MS } }

private const val KEEP_ENDED_MS = 60L * 24 * 60 * 60 * 1000
