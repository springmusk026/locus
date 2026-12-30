package dev.locus.core.data.tasks

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.workflow.WorkflowRender
import dev.locus.core.data.outbox.DeliveryStatus
import dev.locus.core.data.outbox.ReachMeOutbox
import dev.locus.core.data.outbox.RetryResult
import dev.locus.core.data.tasks.triggers.IncomingEvent
import dev.locus.core.data.tasks.triggers.TestEvents
import dev.locus.core.data.tasks.triggers.TriggerEngine
import dev.locus.core.data.tasks.triggers.TriggerState
import dev.locus.core.database.ScheduledTaskDao
import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.database.TriggerEventDao
import dev.locus.core.database.TriggerEventEntity
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.VaultState
import dev.locus.core.model.ModeNote
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.TaskNotify
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerDecision
import dev.locus.core.model.TriggerEventRecord
import dev.locus.core.model.TriggerHealth
import dev.locus.core.model.TriggerSource
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

@Singleton
class TaskRepository(
    private val dao: ScheduledTaskDao,
    private val eventDao: TriggerEventDao,
    /** WorkManager, or a fake in tests. */
    private val work: TaskWork,
    /** Where an ntfy trigger's access token is kept. */
    private val vault: SecretStore,
    /** Each task's time of day and planned run, as WorkManager's side records them; none in tests that don't need them. */
    private val slots: DailySlots = DailySlots { null },
    /** Result notifications to take down once seen; none in tests that don't look. */
    private val notices: TaskResultNotices = TaskResultNotices {},
    /** Where results a reach-me channel didn't take wait to be sent again; none in tests that don't send them. */
    private val outbox: ReachMeOutbox? = null,
    /**
     * Where the locked sections run: they write the slot file through to disk ([TaskTimes]) and the screens call them on
     * the main thread. The caller's own in tests.
     */
    private val io: CoroutineContext = EmptyCoroutineContext,
) {
    @Inject
    constructor(@ApplicationContext context: Context, dao: ScheduledTaskDao, eventDao: TriggerEventDao, vault: SecretStore, outbox: ReachMeOutbox) :
        this(dao, eventDao, WorkManagerTaskWork(context), vault, TaskTimesSlots(context), AndroidTaskResultNotices(context), outbox, Dispatchers.IO)

    /** One lock per task around what reads its row and changes its schedule ([TaskLocks]). */
    private val locks = TaskLocks()

    /** Runs first inside each locked section, with the task's id; tests hold one side there to show the other waits. */
    internal var whileLocked: suspend (taskId: String) -> Unit = {}

    /**
     * Bumped each time a task is scheduled: a time of day lives beside the table ([DailySlots]), so a change to
     * it alone (or one recorded just after the row changed) still reaches what shows it (Tasks, the widget).
     */
    private val scheduled = MutableStateFlow(0L)

    val tasks: Flow<List<ScheduledTask>> = combine(dao.observeAll(), scheduled) { list, _ -> list.map(ScheduledTaskEntity::toModel) }

    /** [id]'s time of day and planned next run, for a task that runs at a time of day ([DailySlots]). */
    fun dailySlot(id: String): DailySlot? = slots.dailySlot(id)

    /** Turns tasks' events into runs (docs/design/event-triggers.md). */
    val triggers = TriggerEngine(dao, eventDao, work)

    internal var clock: () -> Long = System::currentTimeMillis

    /**
     * A new task; [conditions] are when it may run (Settings → Battery & heat has the defaults). With a
     * [trigger], events start it instead of the schedule; [token] is an ntfy topic's access token, kept in
     * the vault. A scheduled task's first run waits [firstRunDelayMillis]. With a [firstRunMinuteOfDay]
     * (minutes after local midnight) and a period of whole days it runs at that wall-clock time every period,
     * through clock changes. Returns the task's id.
     */
    suspend fun create(
        title: String,
        prompt: String,
        intervalMinutes: Long,
        conditions: TaskConditions = TaskConditions(),
        trigger: TaskTrigger? = null,
        token: String? = null,
        firstRunDelayMillis: Long = 0,
        firstRunMinuteOfDay: Int? = null,
        /** How many run chats it keeps ([ScheduledTask.keepRuns]; 0 keeps all). */
        keepRuns: Int = ScheduledTask.KEEP_RUNS_DEFAULT,
        /** When a finished run notifies ([ScheduledTask.notify]); a new task is quiet when there's no news. */
        notify: TaskNotify = TaskNotify.NEWS,
    ): String {
        trigger?.problem?.let { throw IllegalArgumentException(it) }
        val task = ScheduledTaskEntity(
            id = UUID.randomUUID().toString(),
            title = title.trim(),
            prompt = prompt.trim(),
            // WorkManager's minimum period is 15 minutes.
            intervalMinutes = intervalMinutes.coerceAtLeast(MIN_INTERVAL),
            enabled = true,
            createdAt = System.currentTimeMillis(),
            lastRunAt = null,
            lastConversationId = null,
            lastSummary = null,
            requiresCharging = conditions.requiresCharging,
            unmeteredOnly = conditions.unmeteredOnly,
            batteryNotLow = conditions.batteryNotLow,
            triggerJson = trigger?.toJson(),
            triggerStateJson = trigger?.let(::initialState),
            keepRuns = keepRuns.coerceAtLeast(KeepRuns.ALL),
            notifyMode = notify.name,
        )
        locked(task.id) {
            if (trigger != null) setToken(task.id, token)
            dao.upsert(task)
            schedule(task, checkNow = true, firstRunDelayMillis = firstRunDelayMillis, timeOfDay = firstRunMinuteOfDay.takeIf { trigger == null })
        }
        return task.id
    }

    /**
     * Edits [id]'s name, prompt, period, conditions and trigger. A scheduled workflow keeps its plan:
     * [prompt] is the visible text ([WorkflowRender.visible]) and the plan note is carried over. An enabled
     * task is rescheduled. A changed trigger starts from now; [token] null keeps the saved access token while the
     * topic stays on the same server ([TaskTrigger.sameServer]), empty removes it. False when the task is gone.
     * With a token to write or remove and the vault closed, it throws and nothing is changed.
     *
     * [timeOfDay] (minutes after local midnight) is when a scheduled task on whole days runs: a different one
     * than it has (or one for a task on a plain period) moves it there from its next occurrence; null, or the
     * same time, keeps its timing as it is. Ignored for an event trigger or a period that isn't whole days.
     */
    suspend fun update(
        id: String,
        title: String,
        prompt: String,
        intervalMinutes: Long,
        conditions: TaskConditions,
        trigger: TaskTrigger? = null,
        token: String? = null,
        timeOfDay: Int? = null,
        /** How many run chats it keeps ([ScheduledTask.keepRuns]; 0 keeps all); null leaves it as it is. */
        keepRuns: Int? = null,
        /** When a finished run notifies ([ScheduledTask.notify]); null leaves it as it is. */
        notify: TaskNotify? = null,
    ): Boolean {
        trigger?.problem?.let { throw IllegalArgumentException(it) }
        return locked(id) {
            val old = dao.get(id) ?: return@locked false
            val newToken = token.takeIf { trigger?.source == TriggerSource.NTFY }
            val dropToken = leavesTokenServer(old, trigger)
            if (newToken != null || dropToken) vault.requireOpen()
            val note = WorkflowRender.split(old.prompt).second
            val task = old.copy(
                title = title.trim(),
                prompt = prompt.trim() + (note?.let(ModeNote::wrap) ?: ""),
                intervalMinutes = intervalMinutes.coerceAtLeast(MIN_INTERVAL),
                requiresCharging = conditions.requiresCharging,
                unmeteredOnly = conditions.unmeteredOnly,
                batteryNotLow = conditions.batteryNotLow,
            )
            // Column updates, not an upsert of the row read above: a run claiming the task meanwhile keeps its marker.
            if (dao.setDefinition(task.id, task.title, task.prompt, task.intervalMinutes, task.requiresCharging, task.unmeteredOnly, task.batteryNotLow) == 0) return@locked false
            // Applied after the task's next run, and at the next start-up (RunRetention).
            setRunSettings(id, keepRuns, notify)
            if (dropToken) setToken(id, "")
            val checkSource = saveTrigger(old, trigger)
            setToken(id, newToken)
            val newTime = timeOfDay?.takeIf { trigger == null && task.intervalMinutes % TaskTiming.DAY_MINUTES == 0L && it != slots.dailySlot(id)?.minuteOfDay }
            if (task.enabled) {
                schedule(task.copy(triggerJson = trigger?.toJson()), checkNow = checkSource || token != null, timeOfDay = newTime)
            } else if (newTime != null) {
                // Off: the time waits for it to be turned on.
                work.cancel(id, timeOfDay = newTime)
                scheduled.update { it + 1 }
            }
            true
        }
    }

    /**
     * Saves the trigger of an edited task: a changed one starts from now (a new cursor), an unchanged one keeps where its
     * source stands. The user has seen the topic, so its access token may go there ([TriggerState.tokenUnconfirmed]).
     * Whether the source should be checked straight away.
     */
    private suspend fun saveTrigger(old: ScheduledTaskEntity, trigger: TaskTrigger?): Boolean {
        val json = trigger?.toJson()
        val state = TriggerState.fromJson(old.triggerStateJson)
        val changed = json != old.triggerJson
        if (changed) {
            dao.setTrigger(old.id, json)
            trigger?.let { dao.setTriggerState(old.id, initialState(it)) }
        } else if (state.tokenUnconfirmed) {
            dao.setTriggerState(old.id, state.copy(tokenUnconfirmed = false, health = TriggerHealth.WAITING, message = null).toJson())
        }
        return changed || state.tokenUnconfirmed
    }

    /** Whether [trigger] takes the task off the server its access token was saved for: another one, or no ntfy topic, never gets it. */
    private fun leavesTokenServer(old: ScheduledTaskEntity, trigger: TaskTrigger?): Boolean {
        val watched = TaskTrigger.fromJson(old.triggerJson)
        return watched?.source == TriggerSource.NTFY && !watched.sameServer(trigger)
    }

    /** Applies the run settings an edit sets; a null one is left as it is. */
    private suspend fun setRunSettings(id: String, keepRuns: Int?, notify: TaskNotify?) {
        keepRuns?.let { dao.setKeepRuns(id, it.coerceAtLeast(KeepRuns.ALL)) }
        notify?.let { dao.setNotify(id, it.name) }
    }

    /** Changes when [id] may run; an enabled task is rescheduled with the new constraints, keeping its period. */
    suspend fun setConditions(id: String, conditions: TaskConditions): Unit = locked(id) {
        val task = dao.get(id)?.copy(
            requiresCharging = conditions.requiresCharging,
            unmeteredOnly = conditions.unmeteredOnly,
            batteryNotLow = conditions.batteryNotLow,
        ) ?: return@locked
        dao.setDefinition(task.id, task.title, task.prompt, task.intervalMinutes, task.requiresCharging, task.unmeteredOnly, task.batteryNotLow)
        if (task.enabled) schedule(task)
    }

    suspend fun setEnabled(id: String, enabled: Boolean): Unit = locked(id) {
        val old = dao.get(id) ?: return@locked
        val task = old.copy(enabled = enabled)
        // What arrived while it was paused starts nothing: its source is followed from now on, as after a restore.
        if (enabled && !old.enabled) {
            TaskTrigger.fromJson(old.triggerJson)?.let { trigger ->
                dao.setTriggerState(id, TriggerState.fromJson(old.triggerStateJson).restarted(trigger.source, clock()).toJson())
            }
        }
        dao.setEnabled(id, enabled)
        if (enabled) {
            schedule(task, checkNow = true)
        } else {
            // Off means off: a Run now or an event's run, waiting or going, stops too (docs/design/scheduled-runs.md).
            work.cancel(id, runs = true)
            work.unwatch(id)
            eventDao.cancelWaiting(id, TriggerDecision.DISABLED.name, "The task was paused before the run started.")
        }
    }

    suspend fun delete(id: String): Unit = locked(id) {
        // The row goes first: a run stopped below sees its task gone (Android below 12 gives no stop reason).
        dao.delete(id)
        work.cancel(id, runs = true)
        work.unwatch(id)
        // The task is gone already, so a closed vault can't fail the delete: forgetOrphanTokens takes the token at a later start.
        runCatchingCancellable { setToken(id, "") }
        // Its results waiting for a reach-me channel go with it.
        outbox?.forget(id)
    }

    /**
     * At start-up: removes the access tokens of tasks that are gone (deleted while the vault was closed). Only when the
     * vault is open already; it isn't opened for this. Each under its task's lock, so one being made keeps its token.
     */
    suspend fun forgetOrphanTokens() {
        if (vault.vaultState.value != VaultState.Ready) return
        val prefix = SecretStore.triggerToken("")
        for (id in vault.names.first().filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }) {
            locked(id) { if (dao.get(id) == null) setToken(id, "") }
        }
    }

    /**
     * Work [workId], [id]'s run at [minuteOfDay] due at [due], is done: its next run, as [ScheduleUpkeep.handOff]
     * decides from the task's slot, under the task's lock so an edit, a pause or a delete is either all before it or
     * all after. Nothing for a task deleted, turned off or started by events meanwhile.
     */
    suspend fun handOff(id: String, workId: UUID, minuteOfDay: Int, due: Long): Unit = locked(id) {
        val task = dao.get(id)?.takeIf { it.enabled }?.toSchedule()?.takeIf { it.watchNetwork == null } ?: return@locked
        work.handOff(task, workId, minuteOfDay, due)
    }

    /**
     * At start-up: puts back the schedule of each enabled task that has no work waiting for it (a run's hand-off that
     * died half-way before this fix, a cancel that was never followed by its reschedule). One WorkManager query when all
     * is well, and then nothing is written or enqueued. A task whose work is waiting, running or blocked is never
     * touched, and a missed run isn't made up for: a planned time in the past goes to the next one.
     */
    suspend fun repairSchedules() {
        val enabled = withContext(io) { dao.observeAll().first() }.filter { it.enabled }.mapNotNull { it.toSchedule() }
        for (gone in work.missing(enabled)) {
            locked(gone.taskId) {
                // Read again under the lock: an edit, a pause or a run's hand-off may have come first.
                val task = dao.get(gone.taskId)?.takeIf { it.enabled }?.toSchedule()
                if (task != null && work.restore(task)) scheduled.update { it + 1 }
            }
        }
    }

    /**
     * Sends a run's result to the user's reach-me channels (ntfy, Telegram, Gotify, Matrix, a webhook): to all of them
     * now, as before, and again later to each one that failed (docs/design/reach-me-channels.md, "Outbox"). The task is
     * the one run chat [conversationId] belongs to; its run was recorded just before. Never throws but for a stop.
     */
    suspend fun deliver(conversationId: String, title: String, message: String) {
        val outbox = outbox ?: return
        val taskId = try {
            outbox.taskForChat(conversationId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            // Sent all the same, as before; only a retry needs the task.
            null
        }
        outbox.deliver(taskId, conversationId, title, message)
    }

    /** Each task's results that didn't reach a channel at first, by task id, as they change. */
    fun deliveries(): Flow<Map<String, DeliveryStatus>> = outbox?.statuses() ?: flowOf(emptyMap())

    /** Sends [taskId]'s waiting or given-up results now (Retry in Tasks). */
    suspend fun retryDelivery(taskId: String): RetryResult = outbox?.retryNow(taskId) ?: RetryResult.Nothing

    /**
     * Runs [id] now. [fromApp] names another app that asked for it through the automation intents
     * (docs/design/android-bridge.md); the run is then tainted. Returns the request, to wait for with [awaitRunNow].
     */
    fun runNow(id: String, fromApp: String? = null): RunNowRequest = work.runNow(id, fromApp)

    /** Waits for [request] (from [runNow]) to finish: how it ended, with the run's own [RunReport] when its worker returned one. */
    suspend fun awaitRunNow(request: RunNowRequest): RunNowState = work.awaitRunNow(request)

    /** Where [id]'s latest Run now stands (queued, running, how it ended); null when it has none. */
    fun runNowStatus(id: String): Flow<RunNowStatus?> = work.runNowState(id).map { it?.status }.distinctUntilChanged()

    /** Whether [id]'s schedule has a run going, or when its next one is due (null: nothing is scheduled). */
    fun scheduleState(id: String): Flow<ScheduleState?> = work.scheduleState(id)

    /** Whether a run an event started for [id] is waiting or running (null: none). */
    fun eventRuns(id: String): Flow<RunNowStatus?> = work.eventRuns(id)

    /** Records how a run ended; [noNews] says it finished with nothing to tell (see [NoNews]), which Needs you counts as seen. */
    suspend fun recordRun(
        id: String,
        conversationId: String,
        summary: String?,
        outcome: TaskRunOutcome = TaskRunOutcome.DONE,
        noNews: Boolean = false,
    ) {
        dao.setLastRun(id, System.currentTimeMillis(), conversationId, summary?.take(500), outcome.name, noNews)
    }

    /** The user has seen task [id]'s latest result (opened or dismissed it in Needs you). */
    suspend fun markSeen(id: String) {
        dao.markSeen(id)
        notices.seen(listOf(id))
    }

    /**
     * The user opened chat [conversationId]: if it's a task's latest run, that result counts as seen, however the
     * chat was opened (Needs you, Tasks, the result's notification, the chat list).
     */
    suspend fun markSeenForChat(conversationId: String) {
        if (dao.markSeenForChat(conversationId) > 0) {
            notices.seen(dao.observeAll().first().filter { it.lastConversationId == conversationId }.map { it.id })
        }
    }

    /**
     * Chat [conversationId] was just locked: the result notifications of its runs go, since they show the chat's words.
     * A result stays unread (docs/design/app-lock.md).
     */
    suspend fun hideResults(conversationId: String) {
        notices.chatLocked(conversationId)
        // One posted before notifications named their chat.
        val ids = withContext(io) { dao.observeAll().first() }.filter { it.lastConversationId == conversationId }.map { it.id }
        if (ids.isNotEmpty()) notices.seen(ids)
    }

    /** Every task's latest result counts as seen ("Mark all read" in Needs you). */
    suspend fun markAllSeen() {
        dao.markAllSeen()
        notices.seen(dao.observeAll().first().map { it.id })
    }

    /**
     * The task's run marker, if a run holds it and its worker hasn't returned yet (see
     * [ScheduledTaskEntity.runWorkId]). [RunMarker.conversationId] is empty while the run has claimed the
     * task but not yet sent its prompt.
     */
    suspend fun marker(id: String): RunMarker? = dao.get(id)?.marker()

    /**
     * Claims [id] for work [workId], atomically in the database (see [dev.locus.core.database.CLAIM_RUN]):
     * of two workers starting the same task at once, exactly one gets it. Null when another live run holds
     * it; otherwise the claim, with the stale marker it replaced, if any, for the caller to close.
     */
    suspend fun claim(id: String, workId: String, now: Long): RunClaim? = locked(id) {
        dao.claimRun(id, workId, now, staleBefore = now - ScheduledRun.MARKER_STALE.inWholeMilliseconds)?.let { before ->
            RunClaim(before.marker()?.takeIf { it.workId != workId && it.conversationId.isNotEmpty() })
        }
    }

    /**
     * Runs [body], a retry closing its earlier attempt, under [id]'s lock, which [claim] takes too: no other run can take
     * the task over between its look at the marker and its writes. [body] calls nothing that takes the lock itself.
     */
    internal suspend fun <T> closing(id: String, body: suspend () -> T): T = locked(id, body)

    /**
     * Records the chat [workId]'s claimed run sends its prompt to, just before it goes out: from then on a
     * retry of the same work never sends it again. False when [workId] no longer holds the task.
     */
    suspend fun markSent(id: String, workId: String, conversationId: String): Boolean = dao.setRunConversation(id, workId, conversationId) == 1

    /** Releases the claim, only while [workId] holds it (another run may have taken over a stale one). */
    suspend fun clearMarker(id: String, workId: String) {
        dao.releaseRun(id, workId)
    }

    suspend fun get(id: String) = dao.get(id)

    /** [id]'s latest trigger events, newest first (its history). */
    fun events(id: String, limit: Int = TriggerEngine.KEEP): Flow<List<TriggerEventRecord>> =
        eventDao.observeForTask(id, limit).map { rows -> rows.mapNotNull(TriggerEventEntity::toModel) }

    /** The event [eventId], for its run. */
    suspend fun event(eventId: String): TriggerEventEntity? = eventDao.get(eventId)

    /** Records that event [eventId] didn't run after all ([decision]: busy, paused, failed to start). */
    suspend fun recordEventSkipped(eventId: String, decision: TriggerDecision, detail: String) {
        eventDao.setDecision(eventId, decision.name, detail)
    }

    /** Records event [eventId]'s run: its chat, and once it ended, how and with what summary. */
    suspend fun recordEventRun(eventId: String, conversationId: String, outcome: TaskRunOutcome?, summary: String?) {
        eventDao.setRun(eventId, conversationId, outcome?.name, summary?.take(300))
    }

    /** The event whose run is in chat [conversationId], while that run has no outcome recorded; null otherwise. */
    suspend fun openEventRun(conversationId: String): TriggerEventEntity? = eventDao.openRun(conversationId)

    /** Whether [id]'s ntfy trigger has an access token saved (the token itself is never shown again). */
    suspend fun hasToken(id: String): Boolean = vault.get(SecretStore.triggerToken(id)) != null

    /** Keeps where [id]'s trigger source stands. */
    suspend fun setTriggerState(id: String, state: TriggerState) {
        dao.setTriggerState(id, state.toJson())
    }

    /** One extra check of [id]'s trigger source after [delayMillis]. */
    suspend fun checkSoon(id: String, delayMillis: Long) {
        val trigger = TaskTrigger.fromJson(dao.get(id)?.triggerJson) ?: return
        if (trigger.polled) work.checkSoon(id, delayMillis, needsNetwork = trigger.source != TriggerSource.CALENDAR)
    }

    /**
     * "Send a test event": [text] as an event from [id]'s source, through its filter. A match runs even
     * when the task is paused, rate-limited or in quiet hours, and the run treats it like any event:
     * as untrusted text (docs/design/event-triggers.md).
     */
    suspend fun sendTestEvent(id: String, text: String): TriggerEngine.Outcome {
        val trigger = TaskTrigger.fromJson(dao.get(id)?.triggerJson) ?: return TriggerEngine.Outcome(null, null, emptyList())
        return triggers.deliver(id, listOf(TestEvents.of(trigger, text.trim().take(2_000), clock())), pushed = true, test = true)
    }

    /**
     * An event another app sent through `dev.locus.action.EVENT` (docs/design/android-bridge.md), given to
     * every task whose trigger waits for another app's events. [app] is the package Android named, or null.
     * Returns each listening task's title with what happened; empty when no task listens.
     */
    suspend fun appEvent(name: String, text: String?, app: String?, shown: String): List<Pair<String, TriggerEngine.Outcome>> {
        val listening = dao.observeAll().first().filter { TaskTrigger.fromJson(it.triggerJson)?.source == TriggerSource.APP }
        return listening.map { task ->
            val now = clock()
            val event = IncomingEvent(
                source = TriggerSource.APP,
                key = "$now",
                at = now,
                title = "$name · ${shown.take(60)}",
                text = listOfNotNull(name, text).joinToString("\n"),
                details = buildString {
                    appendLine("Source: an event another app sent to Locus")
                    appendLine("App: $shown")
                    appendLine("Event: $name")
                    text?.takeIf { it.isNotBlank() }?.let { appendLine("Text: $it") }
                }.trim(),
                eventName = name,
                app = app,
            )
            task.title to triggers.deliver(task.id, listOf(event), pushed = true)
        }
    }

    /**
     * Stops every scheduled run and trigger check. Before a restore. Each task's time of day stays recorded (a backup
     * doesn't carry it, and a restore that is rolled back must leave it as it was).
     */
    suspend fun cancelAllScheduled() {
        // Under every task's lock: a run handing off as this cancels then finds its own work cancelled, and enqueues nothing.
        val ids = withContext(io) { dao.observeAll().first() }.map { it.id }
        locks.withAll(ids) { withContext(io) { work.cancelAllWork() } }
    }

    /**
     * Schedules exactly the enabled tasks in the database, after a restore replaced it. A task keeps the time of day
     * recorded for its id (a paused one too); what is recorded for ids the database doesn't have is forgotten.
     */
    suspend fun rescheduleAll() {
        val all = withContext(io) { dao.observeAll().first() }
        val ids = all.mapTo(HashSet()) { it.id }
        locks.withAll(ids) { withContext(io) { work.cancelAllWork(forgetTimesExcept = ids) } }
        // Each task as its row is under its lock, so a run's hand-off is all before or all after.
        all.filter { it.enabled }.forEach { listed -> locked(listed.id) { dao.get(listed.id)?.takeIf { it.enabled }?.let { schedule(it) } } }
    }

    /** Runs [body] holding [id]'s lock, on [io]. */
    private suspend fun <T> locked(id: String, body: suspend () -> T): T = locks.withLock(id) {
        withContext(io) {
            whileLocked(id)
            body()
        }
    }

    private suspend fun setToken(id: String, token: String?) {
        when {
            token == null -> Unit
            token.isBlank() -> vault.put(SecretStore.triggerToken(id), null)
            else -> vault.put(SecretStore.triggerToken(id), token.trim())
        }
    }

    /** Where a new trigger starts: an ntfy topic from now (messages from before aren't events); the others from their first check. */
    private fun initialState(trigger: TaskTrigger): String =
        TriggerState(cursor = if (trigger.source == TriggerSource.NTFY) (clock() / 1000).toString() else null).toJson()

    /**
     * A task on a schedule gets its periodic run; an event-triggered one instead gets its source checked
     * every 15 minutes (nothing for another app, which sends its events in), and with [checkNow] a first
     * check straight away, so the task shows at once whether its source works.
     */
    private fun schedule(task: ScheduledTaskEntity, checkNow: Boolean = false, firstRunDelayMillis: Long = 0, timeOfDay: Int? = null) {
        try {
            scheduleWork(task, checkNow, firstRunDelayMillis, timeOfDay)
        } finally {
            scheduled.update { it + 1 }
        }
    }

    private fun scheduleWork(task: ScheduledTaskEntity, checkNow: Boolean, firstRunDelayMillis: Long, timeOfDay: Int?) {
        val trigger = TaskTrigger.fromJson(task.triggerJson)
        if (trigger == null) {
            work.unwatch(task.id)
            work.schedule(task.id, task.intervalMinutes, task.conditions, firstRunDelayMillis, timeOfDay)
            return
        }
        work.cancel(task.id)
        if (!trigger.polled) {
            work.unwatch(task.id)
            return
        }
        val network = trigger.source != TriggerSource.CALENDAR
        work.watch(task.id, network)
        if (checkNow) work.checkSoon(task.id, 0, network)
    }

    private companion object {
        /** WorkManager's minimum period. */
        const val MIN_INTERVAL = 15L
    }
}

/** A successful [TaskRepository.claim]; [abandoned] is a dead run's marker it replaced, whose run was never recorded. */
data class RunClaim(val abandoned: RunMarker?)

/** What setting this task's schedule up again needs; null for a task another app's events start, which has none. */
private fun ScheduledTaskEntity.toSchedule(): TaskSchedule? {
    val trigger = TaskTrigger.fromJson(triggerJson)
    return when {
        trigger == null -> TaskSchedule(id, intervalMinutes, conditions, lastRunAt)
        trigger.polled -> TaskSchedule(id, intervalMinutes, conditions, lastRunAt, watchNetwork = trigger.source != TriggerSource.CALENDAR)
        else -> null
    }
}

private fun ScheduledTaskEntity.marker(): RunMarker? = runWorkId?.let { RunMarker(it, runConversationId.orEmpty(), runStartedAt ?: 0) }

/** The task as the app shows it: [ScheduledTask] with its outcome parsed, its last run's chat and its trigger. */
internal fun ScheduledTaskEntity.toModel(): ScheduledTask {
    val task = ScheduledTask(
        id = id,
        title = title,
        prompt = prompt,
        intervalMinutes = intervalMinutes,
        enabled = enabled,
        lastRunAt = lastRunAt,
        lastSummary = lastSummary,
        lastOutcome = lastOutcome?.let { name -> TaskRunOutcome.entries.firstOrNull { o -> o.name == name } },
        conditions = conditions,
        lastConversationId = lastConversationId,
        trigger = TaskTrigger.fromJson(triggerJson),
        lastSeenRunAt = lastSeenRunAt,
        keepRuns = keepRuns,
        notify = TaskNotify.parse(notifyMode),
        lastNoNews = lastNoNews,
    )
    if (task.trigger == null) return task
    val state = TriggerState.fromJson(triggerStateJson)
    return task.copy(triggerHealth = state.health, triggerMessage = state.message, triggerCheckedAt = state.checkedAt, tokenUnconfirmed = state.tokenUnconfirmed)
}

/** A stored event as the history shows it; null for a row a newer version wrote that this one can't read. */
internal fun TriggerEventEntity.toModel(): TriggerEventRecord? = TriggerEventRecord(
    id = id,
    taskId = taskId,
    source = TriggerSource.entries.firstOrNull { it.name == source } ?: return null,
    receivedAt = receivedAt,
    title = title,
    decision = TriggerDecision.entries.firstOrNull { it.name == decision } ?: return null,
    detail = detail,
    conversationId = conversationId,
    outcome = outcome?.let { o -> TaskRunOutcome.entries.firstOrNull { it.name == o } },
)

/** The run conditions stored on the task. */
internal val ScheduledTaskEntity.conditions: TaskConditions
    get() = TaskConditions(requiresCharging = requiresCharging, unmeteredOnly = unmeteredOnly, batteryNotLow = batteryNotLow)
