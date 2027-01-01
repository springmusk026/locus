package dev.locus.core.data.tasks

import android.app.NotificationManager
import android.content.Context
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import dev.locus.core.data.agent.WakeLockBudget
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.needsyou.NeedsYouNotifier
import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.llm.DeviceConditions
import dev.locus.core.llm.FixedDeviceConditions
import dev.locus.core.model.AppSettings
import dev.locus.core.model.TaskConditions
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.testWorker
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import org.robolectric.Shadows
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlin.coroutines.ContinuationInterceptor

/**
 * A [TaskWorker] over a [TestGraph], on Robolectric's application, with WorkManager's test instance. Its tasks are a
 * [TaskRepository] over the real [WorkManagerTaskWork] (the times in [TaskTimes], the work in WorkManager), and its
 * runs keep [RunRecords] under the graph's root.
 *
 * WorkManager builds its own workers with [workers] (end-to-end tests drive it with its TestDriver): they run on the
 * test's dispatcher, and each is noted in [started] as it starts and in [finished] as it returns.
 */
internal class TaskWorkerFixture(test: TestScope, val context: Context) {
    /** The workers WorkManager itself started: their work id and the attempt each saw. */
    val started = mutableListOf<Pair<UUID, Int>>()

    /** What each worker WorkManager started returned, in order. */
    val finished = Channel<ListenableWorker.Result>(Channel.UNLIMITED)

    private val workers = object : WorkerFactory() {
        override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? =
            if (workerClassName == TaskWorker::class.java.name) Observed(appContext, workerParameters, this@TaskWorkerFixture) else null
    }

    init {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder()
                .setExecutor(SynchronousExecutor())
                .setWorkerFactory(workers)
                .setWorkerCoroutineContext(test.coroutineContext[ContinuationInterceptor]!!)
                .build(),
        )
    }

    val graph = TestGraph(
        test.backgroundScope,
        AppSettings(
            providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
            autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        ),
    )
    var conditions: DeviceConditions = FixedDeviceConditions()
    val ledger = MemoryLedger()
    val budget = WakeLockBudget(ledger)
    val lock = AppLock.forTest(graph.settingsRepository, DeviceSecurity { true }, test.backgroundScope)
    private val needsYou = NeedsYouNotifier(context, graph.proposals, lock)
    val records = RunRecords(File(graph.root, "run-records"))

    /** The clock and zone of the schedule and of every run built here; the phone's until a test sets its own. */
    var clock: () -> Long = System::currentTimeMillis
    var zone: ZoneId = ZoneId.systemDefault()

    /** What the real schedule asks of WorkManager, counted. */
    val queue = CountingQueue(WorkManagerTaskQueue { WorkManager.getInstance(context) })
    val work = WorkManagerTaskWork(context, lazy { TaskTimes(context) }, queue).also { w ->
        w.clock = { clock() }
        w.zone = { zone }
    }
    val tasks = TaskRepository(
        graph.database.scheduledTaskDao, graph.database.triggerEventDao, work, graph.secrets, TaskTimesSlots(context), outbox = graph.outbox,
    )

    /** A run as the app builds one, over the same stores: a new one stands for a new process. */
    fun newRun() = ScheduledRun(tasks, graph.conversations, graph.settingsRepository, graph.runner, graph.secrets, proposals = graph.proposals, records = records)
        .also { it.clock = { clock() } }

    val scheduled = newRun()

    /** Task [TASK] as stored, every [interval] minutes. */
    suspend fun task(interval: Long = TaskTiming.DAY_MINUTES, workId: String? = null, chat: String? = null, enabled: Boolean = true, lastRunAt: Long? = null, triggerJson: String? = null) {
        graph.database.scheduledTaskDao.upsert(
            ScheduledTaskEntity(
                TASK, "Morning plan", "Write my plan", interval, enabled, 0, lastRunAt, null, null,
                runWorkId = workId, runConversationId = chat, runStartedAt = workId?.let { System.currentTimeMillis() },
                triggerJson = triggerJson,
            ),
        )
    }

    /** The input of a run at [MINUTE] each day, due at [due], with that slot recorded as the task's. */
    fun daily(due: Long): Data {
        TaskTimes(context).setDaily(TASK, MINUTE, due)
        return workDataOf(TaskWorker.KEY_TASK_ID to TASK, TaskWorker.KEY_AT_MINUTE to MINUTE, TaskWorker.KEY_DUE to due)
    }

    /** [daily], with the run enqueued in WorkManager as the schedule enqueues it: the input and its work id. */
    fun enqueuedDaily(due: Long, now: Long, conditions: TaskConditions = TaskConditions()): Pair<Data, UUID> {
        val input = daily(due)
        enqueueDailyRun(WorkManager.getInstance(context), TASK, MINUTE, Instant.ofEpochMilli(due), Instant.ofEpochMilli(now), conditions, androidx.work.ExistingWorkPolicy.REPLACE)
        return input to waiting().single().id
    }

    fun worker(input: Data, tags: List<String> = emptyList(), id: UUID = UUID.randomUUID(), attempt: Int = 0, run: ScheduledRun = scheduled) =
        testWorker(context, input, tags, id, attempt) { c, p -> build(c, p, run) }

    private fun build(c: Context, p: WorkerParameters, run: ScheduledRun = scheduled) =
        TaskWorker(c, p, run, tasks, conditions, graph.settingsRepository, lock, needsYou, graph.proposals, budget)

    /** The next day's run WorkManager has waiting, if any. */
    fun nextDaily(): WorkInfo? =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(taskWorkName(TASK)).get().singleOrNull { it.state == WorkInfo.State.ENQUEUED }

    /** Every work under [name] (the task's schedule by default) that hasn't finished. */
    fun waiting(name: String = taskWorkName(TASK)): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(name).get().filter { it.state in UNFINISHED }

    /** The prompts that reached the scripted provider. */
    fun prompts() = graph.requests.count { it.url.host == "llm.test" && it.url.encodedPath.endsWith("/chat/completions") }

    /** The task result notifications posted. */
    fun results() = Shadows.shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.filter { it.channelId == "task_results" }

    /** A [TaskWorker] WorkManager started, noted as it starts and as it returns. */
    private class Observed(context: Context, params: WorkerParameters, private val f: TaskWorkerFixture) : CoroutineWorker(context, params) {
        private val inner = f.build(context, params)

        override suspend fun doWork(): Result {
            f.started += id to runAttemptCount
            return inner.doWork().also { f.finished.send(it) }
        }
    }

    companion object {
        const val TASK = "t"
        const val MINUTE = 8 * 60
        const val DAY_MS = 24 * 60 * 60 * 1000L
    }
}

/** [TaskQueue] passed through to [real], counting what was asked of it. */
internal class CountingQueue(private val real: TaskQueue) : TaskQueue {
    var enqueues = 0
    var queries = 0

    override fun enqueueDaily(taskId: String, minuteOfDay: Int, due: Instant, now: Instant, conditions: TaskConditions) {
        enqueues++
        real.enqueueDaily(taskId, minuteOfDay, due, now, conditions)
    }

    override fun enqueuePeriodic(taskId: String, intervalMinutes: Long, conditions: TaskConditions, initialDelayMillis: Long) {
        enqueues++
        real.enqueuePeriodic(taskId, intervalMinutes, conditions, initialDelayMillis)
    }

    override fun cancelUnique(name: String) = real.cancelUnique(name)

    override fun cancelTagged(tag: String) = real.cancelTagged(tag)

    override suspend fun state(id: UUID): WorkInfo.State? = real.state(id).also { queries++ }

    override suspend fun unfinished(name: String): List<UUID> = real.unfinished(name).also { queries++ }

    override suspend fun unfinishedCount(names: List<String>): Int = real.unfinishedCount(names).also { queries++ }
}
