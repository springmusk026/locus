package dev.locus.core.data.tasks

import android.app.NotificationManager
import android.content.Context
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.WorkInfo
import androidx.work.WorkManager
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
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.TestScope
import org.robolectric.Shadows
import java.util.UUID

/** A [TaskWorker] over a [TestGraph], on Robolectric's application, with WorkManager's test instance. */
internal class TaskWorkerFixture(test: TestScope, val context: Context) {
    init {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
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
    val scheduled = ScheduledRun(graph.tasks, graph.conversations, graph.settingsRepository, graph.runner, graph.secrets, proposals = graph.proposals)

    /** Task [TASK] as stored, every [interval] minutes. */
    suspend fun task(interval: Long = TaskTiming.DAY_MINUTES, workId: String? = null, chat: String? = null) {
        graph.database.scheduledTaskDao.upsert(
            ScheduledTaskEntity(
                TASK, "Morning plan", "Write my plan", interval, true, 0, null, null, null,
                runWorkId = workId, runConversationId = chat, runStartedAt = workId?.let { System.currentTimeMillis() },
            ),
        )
    }

    /** The input of a run at [MINUTE] each day, due at [due], with that slot recorded as the task's. */
    fun daily(due: Long): Data {
        TaskTimes(context).setDaily(TASK, MINUTE, due)
        return workDataOf(TaskWorker.KEY_TASK_ID to TASK, TaskWorker.KEY_AT_MINUTE to MINUTE, TaskWorker.KEY_DUE to due)
    }

    fun worker(input: Data, tags: List<String> = emptyList(), id: UUID = UUID.randomUUID()) =
        testWorker(context, input, tags, id) { c, p ->
            TaskWorker(c, p, scheduled, conditions, graph.settingsRepository, lock, needsYou, graph.proposals, budget)
        }

    /** The next day's run WorkManager has waiting, if any. */
    fun nextDaily(): WorkInfo? =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(taskWorkName(TASK)).get().singleOrNull { it.state == WorkInfo.State.ENQUEUED }

    /** The task result notifications posted. */
    fun results() = Shadows.shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.filter { it.channelId == "task_results" }

    companion object {
        const val TASK = "t"
        const val MINUTE = 8 * 60
        const val DAY_MS = 24 * 60 * 60 * 1000L
    }
}
