package dev.locus.core.data.tasks.random

import android.content.Context
import android.content.res.Resources
import androidx.work.workDataOf
import dev.locus.core.agent.BudgetReached
import dev.locus.core.data.agent.NotificationPhrases
import dev.locus.core.data.agent.WakeLockBudget
import dev.locus.core.data.attention.AttentionList
import dev.locus.core.data.attention.AttentionNotifier
import dev.locus.core.data.attention.ChatNotices
import dev.locus.core.data.attention.attentionOf
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.needsyou.NeedsYou
import dev.locus.core.data.needsyou.NeedsYouNotifier
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.tasks.AndroidTaskResultNotices
import dev.locus.core.data.tasks.MemoryLedger
import dev.locus.core.data.tasks.RunChatsChecked
import dev.locus.core.data.tasks.RunRecords
import dev.locus.core.data.tasks.RunRetention
import dev.locus.core.data.tasks.ScheduledRun
import dev.locus.core.data.tasks.TaskRepository
import dev.locus.core.data.tasks.TaskWorker
import dev.locus.core.data.tasks.testWorker
import dev.locus.core.llm.FixedDeviceConditions
import dev.locus.core.testing.TestProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/** One process of the app: [process]'s graph with what the tasks, Needs you, the lock and the notifications add to it, wired as Hilt does. */
internal class RandomApp(val process: TestProcess, private val context: Context, private val clock: () -> Long) {
    val graph = process.graph
    private val noBackup = graph.context.noBackupFilesDir
    private val scope = process.scope
    val lock = AppLock.forTest(graph.settingsRepository, DeviceSecurity { true }, scope)
    val drafts = ChatDrafts(File(noBackup, ChatDrafts.DIR))
    private val notices = ChatNotices.of(context)
    val deleter = graph.chatDeleter(drafts, appLock = lock, notices = notices)
    val tasks = TaskRepository(
        process.daos.scheduledTaskDao, process.daos.triggerEventDao, graph.taskWork, graph.secrets,
        notices = AndroidTaskResultNotices(context), outbox = graph.outbox,
    )
    private val notifier = NeedsYouNotifier(context, graph.proposals, lock)
    val needsYou = NeedsYou(
        graph.runner, graph.proposals, tasks, graph.conversations, graph.receipts, lock, notifier, clock, tickMs = null,
    )
    val records = RunRecords(File(noBackup, "run-records"), clock)
    private val scheduled = ScheduledRun(
        tasks, graph.conversations, graph.settingsRepository, graph.runner, graph.secrets, proposals = graph.proposals, records = records,
    )

    /** Its prune is called by hand, where the app starts it: on its own it would run on a real thread, beside the actions. */
    val retention = RunRetention(
        process.daos.conversationDao, process.daos.scheduledTaskDao, graph.settingsRepository, graph.runner, deleter, notices, drafts, scope,
        checked = RunChatsChecked(File(noBackup, "run-chats-checked")),
    ).also { it.onScreen = { emptySet() } }

    private val notifying = Job(scope.coroutineContext.job)
    private val attention = AttentionNotifier(
        context, AttentionList.forTest(graph.runner.states.map { attentionOf(it, emptyMap()) }, scope, clock = clock), lock, Phrases, CoroutineScope(scope.coroutineContext + notifying),
    )

    init {
        tasks.clock = clock
        scheduled.clock = clock
        // Virtual time runs on while a real thread works; the test's clock doesn't, and no run may end by it.
        scheduled.budget = 10_000.days
        graph.runner.wallClock = clock
        graph.runner.parkAfter = 1.seconds
    }

    /** Just before the process dies: its notifier follows the JVM's one process lifecycle, which would keep every process in memory. */
    suspend fun stopNotifying() = notifying.cancelAndJoin()

    /** As `LocusApplication` starts: what the last process left is finished, and ten seconds later the old run chats go. */
    suspend fun start(beforeTheSweep: suspend () -> Unit) {
        attention.start()
        scope.launch { deleter.finishCutShort() }
        delay(1_000)
        beforeTheSweep()
        delay(10_000)
        scope.launch {
            retention.pruneAll()
            tasks.repairSchedules()
        }.join()
    }

    /** The worker WorkManager builds for work [workId] of [taskId]. */
    fun worker(taskId: String, workId: UUID, runNow: Boolean, attempt: Int): TaskWorker =
        testWorker(context, workDataOf(TaskWorker.KEY_TASK_ID to taskId), listOfNotNull(TaskWorker.TAG_RUN_NOW.takeIf { runNow }), workId, attempt) { c, params ->
            TaskWorker(
                c, params, scheduled, tasks, FixedDeviceConditions(), graph.settingsRepository, lock, notifier, graph.proposals, WakeLockBudget(MemoryLedger()),
            ).also { it.clock = clock }
        }

    /** What the chat's lock button does (`ChatLockViewModel.setLocked`). */
    suspend fun setLocked(chat: String, locked: Boolean) {
        lock.setChatLocked(chat, locked)
        if (locked) {
            notices.clearFinished(chat)
            tasks.hideResults(chat)
            graph.conversations.detachRun(chat)
        }
        notifier.refresh()
    }

    /** Names the file a call writes, so a notification that shows too much is noticed. */
    private object Phrases : NotificationPhrases {
        override fun toolActivity(resources: Resources, tool: String) = "Using $tool"
        override fun toolLabel(resources: Resources, tool: String, argumentsJson: String) = "$tool $argumentsJson"
        override fun budgetReached(resources: Resources, reached: BudgetReached) = "Paused"
    }
}
