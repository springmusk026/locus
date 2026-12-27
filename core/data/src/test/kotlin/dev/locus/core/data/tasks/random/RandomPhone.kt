package dev.locus.core.data.tasks.random

import android.app.NotificationManager
import android.content.Context
import androidx.work.WorkInfo
import dev.locus.core.data.tasks.TaskWorker
import dev.locus.core.model.AppSettings
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestDisk
import dev.locus.core.testing.TestProcess
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.util.UUID

/** The model's reply to one request; [status] 400 is a refusal, which ends a run as failed. */
internal class Reply(val body: String, val status: HttpStatusCode = HttpStatusCode.OK)

/** A run WorkManager started: its [job], and the reply its request waits for, until [reply] is given one. */
internal class Going(val taskId: String, val workId: UUID, val worker: TaskWorker, val job: Job) {
    var chat: String? = null
    var reply: CompletableDeferred<Reply>? = null

    /** What the model said to it, or will. */
    var answer: Answer? = null

    /** The user wrote in its chat while it went on. */
    var takenOver = false
}

/**
 * A phone with Locus on it: one [app] process at a time over the same storage, WorkManager's part of a task's runs, and a
 * model that answers with [next]. The database is the real one in a file.
 */
internal class RandomPhone(private val test: TestScope, private val context: Context) {
    private val folders = mutableListOf(Files.createTempDirectory("locus-random").toFile())

    /** The phone's clock: only the actions move it. It starts far ahead of the machine's, whose time nothing here may depend on. */
    var now = 4_000_000_000_000L

    /** What the model says next to a new prompt; after a tool's result it says [after]. */
    var next: suspend () -> Reply = { Reply(ScriptedProvider.text("Done.")) }
    var after = "Done."

    /** How often the model was asked. */
    @Volatile var asked = 0
        private set

    /** The run that waits for its reply. */
    var going: Going? = null

    var app = process(TestDisk(folders.first(), SETTINGS))
        private set

    private fun process(disk: TestDisk): RandomApp {
        val process = TestProcess(disk, test.testScheduler, clock = { now })
        process.graph.proposalClock = now
        process.graph.http = { request ->
            asked++
            val messages = Json.parseToJsonElement((request.body as TextContent).text).jsonObject.getValue("messages").jsonArray
            val told = messages.last().jsonObject["role"]?.jsonPrimitive?.content == "tool"
            val reply = if (told) Reply(ScriptedProvider.text(after)) else next()
            respond(reply.body, reply.status, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }
        return RandomApp(process, context) { now }
    }

    /** [block] on the application scope's dispatcher. */
    suspend fun <T> inApp(block: suspend RandomApp.() -> T): T = withContext(app.process.scope.coroutineContext) { app.block() }

    /** Until no chat works, but for the run that waits for its reply. Real time passes only for work on a real thread. */
    suspend fun settle() {
        delay(1)
        var looks = 0
        while (app.graph.runner.activeCount > 0) {
            if (looks++ >= QUICK_LOOKS) withContext(Dispatchers.Default) { delay(1) }
            delay(5)
        }
        delay(1_000)
    }

    /**
     * Virtual time runs on while work on a real thread is waited for, straight to the next thing due: a card's expiry in
     * seven days, say. With this, only in small steps. Not while the clock is moved, which would take it forever.
     */
    private var pacer = pace()

    private fun pace(): Job = test.backgroundScope.launch { while (true) delay(STEP_MS) }

    suspend fun move(ms: Long) {
        now += ms
        app.graph.proposalClock = now
        pacer.cancel()
        delay(ms)
        pacer = pace()
        settle()
    }

    /** Starts task [taskId]'s work [workId], and waits until it ended or asked for the reply it is made to wait for. */
    suspend fun start(taskId: String, workId: UUID, runNow: Boolean, wait: Boolean, attempt: Int = 0): Going {
        val before = chats()
        val worker = app.worker(taskId, workId, runNow, attempt)
        val reply = CompletableDeferred<Reply>()
        val waiting = CompletableDeferred<Unit>()
        if (wait) {
            val then = next
            next = { next = then; waiting.complete(Unit); reply.await() }
        }
        val job = app.process.scope.launch { worker.doWork() }
        job.invokeOnCompletion { waiting.complete(Unit) }
        waiting.takeIf { wait }?.await() ?: job.join()
        settle()
        return Going(taskId, workId, worker, job).also {
            it.chat = (chats() - before).singleOrNull()
            it.reply = reply
        }
    }

    /** WorkManager stops the run that goes on, as it does when its work is cancelled. */
    suspend fun cancel(run: Going) {
        run.worker.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP)
        run.job.cancel()
        run.job.join()
        settle()
    }

    suspend fun chats(): Set<String> = app.process.stored.conversationDao.observeVisible().first().mapTo(LinkedHashSet()) { it.id }

    /** The process dies and Locus starts again. WorkManager keeps what it had, and runs again the work that was cut off. */
    suspend fun restart(retried: suspend () -> Unit) {
        val old = app
        val cut = going
        old.stopNotifying()
        val disk = old.process.end().also { folders += it.root }
        old.process.close()
        app = process(disk)
        app.graph.taskWork.scheduled += old.graph.taskWork.scheduled
        going = null
        app.start {
            if (cut != null) start(cut.taskId, cut.workId, runNow = false, wait = false, attempt = 1)
            retried()
        }
        settle()
    }

    /** How work [workId] recorded its end; a run that was turned off leaves no record. */
    fun outcome(workId: UUID): RunSeen =
        app.records.read(workId.toString())?.let { RunSeen(it.outcome, it.noNews) } ?: RunSeen(TaskRunOutcome.STOPPED, noNews = false)

    suspend fun close() {
        app.stopNotifying()
        folders += app.process.end().root
        app.process.close()
        folders.forEach { it.deleteRecursively() }
        context.getSystemService(NotificationManager::class.java).cancelAll()
    }

    private companion object {
        const val QUICK_LOOKS = 200
        const val STEP_MS = 5L
        val SETTINGS = AppSettings(
            providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
            autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        )
    }
}
