package dev.locus.core.data.outbox

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.integrations.OutboundGuard
import dev.locus.core.agent.integrations.ReachMe
import dev.locus.core.agent.integrations.Telegram
import dev.locus.core.database.ReachMeOutboxDao
import dev.locus.core.database.ReachMeOutboxEntity
import dev.locus.core.database.ScheduledTaskDao
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.valuesOrThrow
import dev.locus.core.model.TaskTrigger
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A task result a reach-me channel didn't take, kept and sent again (docs/design/reach-me-channels.md, "Outbox"). The
 * first send goes out at once to every channel, as before; only the channels that failed are queued, one row each, and
 * tried again with a doubling wait ([OutboxPolicy]) while the phone is online. Results that wait for the same channel
 * go out as one digest ([OutboxDigest]); a task's quiet hours hold its results until they end.
 *
 * A row keeps the channel's name, never its credentials: those are read from the vault at each send, so a channel the
 * user changes or removes meanwhile is honoured. The stored text is scrubbed of vault values and token-shaped text.
 * Sends from the worker and from Retry take one lock, so a result is never sent twice at once.
 */
@Singleton
class ReachMeOutbox(
    private val dao: ReachMeOutboxDao,
    /** For each task's quiet hours. */
    private val tasks: ScheduledTaskDao,
    private val http: HttpClient,
    /** The channels' settings, read at send time. */
    private val secrets: SecretResolver,
    /** The vault's values, taken out of the text before it's stored ([valuesOrThrow]); throws when they can't be read. */
    private val vaultValues: suspend () -> Collection<String>,
    private val work: OutboxWork,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Whether the phone is online, for Retry: offline, it waits for the network instead of failing at once. */
    private val online: () -> Boolean = { true },
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        dao: ReachMeOutboxDao,
        tasks: ScheduledTaskDao,
        http: HttpClient,
        secrets: SecretResolver,
        vault: SecretStore,
    ) : this(dao, tasks, http, secrets, vault::valuesOrThrow, WorkManagerOutboxWork(context), online = { onInternet(context) })

    private val lock = Mutex()

    /** The task whose run chat [conversationId] is, if any ([ReachMeOutboxDao.taskForChat]). */
    suspend fun taskForChat(conversationId: String): String? = dao.taskForChat(conversationId)

    /**
     * Sends a run's result to every reach-me channel now, as before, and queues it for each channel that failed
     * ([taskId] null: there's no task to show it under, so nothing is queued). A failure here is logged, never thrown:
     * the run is recorded already. A stop is rethrown.
     */
    suspend fun deliver(taskId: String?, conversationId: String, title: String?, message: String) {
        try {
            val failed = ReachMe.send(http, secrets, title, message, guard = guardFor(listOf(message))).filter { it.error != null }
            if (taskId != null && failed.isNotEmpty()) queue(taskId, conversationId, title, message, failed)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            runCatching { Log.w(TAG, "A result couldn't be sent to the reach-me channels", e) }
        }
    }

    /** Stores [failed]'s channels for [message], scrubbed. If the vault can't be read, nothing is stored unscrubbed: nothing is. */
    private suspend fun queue(taskId: String, conversationId: String, title: String?, message: String, failed: List<ReachMe.Outcome>) {
        val scrubber = try {
            SecretScrubber(vaultValues())
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            runCatching { Log.w(TAG, "The vault couldn't be read, so the failed result isn't queued", e) }
            null
        } ?: return
        fun clean(text: String) = Telegram.scrub(scrubber.scrub(text), null)
        val now = clock()
        val rows = failed.map {
            ReachMeOutboxEntity(
                id = LINK_SAFE_PREFIX + UUID.randomUUID(), taskId = taskId, conversationId = conversationId, channel = it.channel,
                title = title?.let(::clean), body = clean(message), createdAt = now, expiresAt = now + OutboxPolicy.MAX_AGE_MS,
                attempts = 1, nextAttemptAt = now + OutboxPolicy.backoff(1), state = ReachMeOutboxEntity.QUEUED,
                lastError = it.error, updatedAt = now,
            )
        }
        lock.withLock {
            prune(now)
            // Checked under the lock [forget] takes: a task deleted while its result was out gets no rows after its delete.
            if (tasks.get(taskId) != null) {
                dao.insert(rows)
                scheduleNext()
            }
        }
    }

    /**
     * Sends what's due (the worker): prunes old rows, gives up on rows past their day or out of tries, holds rows of a
     * task in its quiet hours until they end, and sends the rest, one message per channel. Schedules the next run and
     * returns when it is, or null when nothing waits.
     */
    suspend fun flush(): Long? = lock.withLock {
        val now = clock()
        prune(now)
        val (spent, live) = dao.due(now, now - OutboxPolicy.STALE_SENDING_MS).partition { OutboxPolicy.spent(it, now) }
        if (spent.isNotEmpty()) dao.update(spent.map { it.copy(state = ReachMeOutboxEntity.GAVE_UP, updatedAt = now) })
        val quietUntil = live.map { it.taskId }.distinct().associateWith { id ->
            OutboxPolicy.quietUntil(TaskTrigger.fromJson(tasks.get(id)?.triggerJson)?.quietHours, now, zone())
        }
        val (held, ready) = live.partition { quietUntil[it.taskId] != null }
        if (held.isNotEmpty()) {
            dao.update(held.map { it.copy(state = ReachMeOutboxEntity.QUEUED, nextAttemptAt = quietUntil.getValue(it.taskId)!!, updatedAt = now) })
        }
        // Once a row is marked sending, the send, its outcome and the next run are seen through even if the worker is
        // stopped: a row left sending would wait for the stale bound. (Each send's own schedule replaces this worker.)
        withContext(NonCancellable) {
            ready.groupBy { it.channel }.forEach { (channel, rows) -> send(channel, rows) }
            scheduleNext()
        }
    }

    /**
     * Sends [taskId]'s waiting and given-up results now, whatever its quiet hours (the user asked), each with a new
     * day and a full set of tries; a send a dead process left (stale, shown as waiting) is taken too. Offline, they're
     * queued for when the network is back instead.
     */
    suspend fun retryNow(taskId: String): RetryResult = lock.withLock {
        val now = clock()
        prune(now)
        val rows = dao.forTask(taskId)
            .filter { it.state == ReachMeOutboxEntity.QUEUED || it.state == ReachMeOutboxEntity.GAVE_UP || staleSending(it, now) }
            .map { it.copy(attempts = 0, expiresAt = maxOf(it.expiresAt, now + OutboxPolicy.MAX_AGE_MS)) }
        // The screen that asked may go away mid-send (its scope cancelled): what was started is finished and scheduled.
        withContext(NonCancellable) {
            val result = when {
                rows.isEmpty() -> RetryResult.Nothing
                !online() -> {
                    dao.update(rows.map { it.copy(state = ReachMeOutboxEntity.QUEUED, nextAttemptAt = now, updatedAt = now) })
                    RetryResult.Offline
                }
                else -> {
                    val failed = rows.groupBy { it.channel }.flatMap { (channel, group) -> send(channel, group) }
                        .filter { it.state != ReachMeOutboxEntity.DELIVERED }
                    if (failed.isEmpty()) RetryResult.Delivered else RetryResult.Failed(failed.firstNotNullOfOrNull { it.lastError }.orEmpty())
                }
            }
            scheduleNext()
            result
        }
    }

    /** Each task's delivery as Tasks shows it ([DeliveryStatus]), as the outbox changes. */
    fun statuses(): Flow<Map<String, DeliveryStatus>> = dao.observeAll().map { deliveryStatuses(it, clock()) }

    /** Drops [taskId]'s rows: the task was deleted. Under the lock, so a result being queued meanwhile sees it gone. */
    suspend fun forget(taskId: String) {
        lock.withLock { dao.deleteForTask(taskId) }
    }

    /**
     * Sends [rows] to [channel] as one message, marked as sending meanwhile; returns them as they ended. A run is
     * scheduled for when they'd go stale before they're marked, so if this process dies mid-send they're sent again.
     */
    private suspend fun send(channel: String, rows: List<ReachMeOutboxEntity>): List<ReachMeOutboxEntity> {
        val now = clock()
        work.schedule(now + OutboxPolicy.STALE_SENDING_MS)
        dao.update(rows.map { it.copy(state = ReachMeOutboxEntity.SENDING, updatedAt = now) })
        val message = OutboxDigest.of(rows.map(::linkSafe))
        val outcome = try {
            val guard = guardFor(rows.filter { it.id.startsWith(LINK_SAFE_PREFIX) }.map { it.body })
            ReachMe.send(http, secrets, message.title, message.body, only = setOf(channel), guard = guard).firstOrNull { it.channel == channel }
        } catch (e: CancellationException) {
            // Only outside NonCancellable (never from flush or retryNow): left as sending, the run scheduled above sends it.
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            ReachMe.Outcome(channel, OutboxPolicy.SEND_FAILED)
        }
        return OutboxPolicy.settle(rows, outcome, clock()).also { dao.update(it) }
    }

    /**
     * Task results are background runs' answers, made link-safe for their run before they got here
     * ([dev.locus.core.data.agent.AgentRunner.forChannels]): every send of one goes as link-safe plain text, checked
     * again after each channel cuts it (and after a digest cuts each result), trusting only the hosts still intact in
     * the whole results as stored. Titles don't add trusted hosts: a host only in a title is shown as text. Only rows
     * whose id starts with [LINK_SAFE_PREFIX] were stored link-safe; older rows add no trusted hosts, and are made
     * link-safe with none before they go into a message ([linkSafe]), so their addresses go out as text.
     */
    private fun guardFor(texts: List<String?>) = OutboundGuard.keepingHostsIn(texts)

    /** Deletes delivered rows after a day and given-up ones after a week. */
    private suspend fun prune(now: Long) {
        dao.prune(now - OutboxPolicy.KEEP_DELIVERED_MS, now - OutboxPolicy.KEEP_GAVE_UP_MS)
    }

    /** Schedules the worker for the next row due, or cancels it when none waits, under [lock]; returns when that is. */
    private suspend fun scheduleNext(): Long? {
        val next = dao.nextDue(OutboxPolicy.STALE_SENDING_MS)
        if (next != null) work.schedule(next) else work.cancel()
        return next
    }

    internal companion object {
        private const val TAG = "ReachMeOutbox"

        /** Starts the id of a row whose texts were made link-safe before they were stored; older rows have a bare UUID. */
        const val LINK_SAFE_PREFIX = "safe-"

        /**
         * [row] as it goes into a message: as stored when it was stored link-safe ([LINK_SAFE_PREFIX]); otherwise its
         * title and text made link-safe with no trusted host first, so a host another row in the same digest trusts
         * doesn't keep its addresses.
         */
        private fun linkSafe(row: ReachMeOutboxEntity): ReachMeOutboxEntity {
            if (row.id.startsWith(LINK_SAFE_PREFIX)) return row
            val none = OutboundGuard(emptySet())
            return row.copy(title = row.title?.let(none::text), body = none.text(row.body))
        }
    }
}
