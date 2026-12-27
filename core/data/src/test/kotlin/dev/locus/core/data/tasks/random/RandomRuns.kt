package dev.locus.core.data.tasks.random

import dev.locus.core.model.TaskConditions
import dev.locus.core.model.TaskNotify
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.testing.ScriptedProvider
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.first
import java.util.UUID

/** What the model answers a run with. [SAME_FILE] is a file to write that is the same one each time for a task, [NEW_FILE] another each time. */
internal enum class Says { NEWS, NO_NEWS, REFUSED, SAME_FILE, NEW_FILE }

/** An answer made ready: the [word] in it, and the file [path] it writes, if it does. */
internal class Answer(val says: Says, val word: String, path: String) {
    val path = path.takeIf { says == Says.SAME_FILE || says == Says.NEW_FILE }

    val reply = when (says) {
        Says.NEWS -> Reply(ScriptedProvider.text("News $word"))
        Says.NO_NEWS -> Reply(ScriptedProvider.text("Nothing $word\nNO_NEWS"))
        Says.REFUSED -> Reply("""{"error":{"message":"refused $word"}}""", HttpStatusCode.BadRequest)
        else -> Reply(ScriptedProvider.toolCall("call-$word", "write_file", """{"path":"$path","content":"x"}"""))
    }
}

/** What happens to tasks: the user's changes, and runs WorkManager starts. */
internal class RunActions(private val phone: RandomPhone, private val model: RandomModel) {
    private var made = 0

    /** Every task ever made, deleted ones too: WorkManager may start work for one that is just going. */
    private val all = mutableListOf<String>()

    suspend fun take(action: Action): String? = when (action.what) {
        What.CREATE -> create(action)
        What.FINISH -> finish(action)
        else -> action.of(all)?.let { onTask(it, action) }
    }

    private suspend fun onTask(id: String, action: Action): String? {
        val task = model.tasks[id]
        return when {
            action.what in What.RUN..What.START -> run(id, task, action)
            task == null -> null
            action.what == What.EDIT -> edit(task, action)
            else -> switch(task, action.what)
        }
    }

    private suspend fun create(action: Action): String? {
        val name = "Task ${++made}"
        val (keep, mode) = KEEP[action.how % KEEP.size] to TaskNotify.entries[action.who % TaskNotify.entries.size]
        val id = phone.inApp { tasks.create(name, "Look at $name", 60, keepRuns = keep, notify = mode) }
        model.tasks[id] = ModelTask(id, name, keep, mode)
        all += id
        return null
    }

    private suspend fun edit(task: ModelTask, action: Action): String? {
        task.keep = KEEP[action.how % KEEP.size]
        if (action.how % 2 == 0) task.name += "+"
        phone.inApp { tasks.update(task.id, task.name, "Look at ${task.name}", 120, TaskConditions(), keepRuns = task.keep) }
        return null
    }

    /** Pauses, resumes or deletes [task]; WorkManager then stops the run it cancelled. */
    private suspend fun switch(task: ModelTask, what: What): String? {
        val stopped = phone.app.graph.taskWork.stoppedRuns
        stopped.clear()
        phone.inApp { if (what == What.DELETE_TASK) tasks.delete(task.id) else tasks.setEnabled(task.id, what == What.RESUME) }
        task.enabled = what == What.RESUME
        val run = phone.going?.takeIf { it.taskId == task.id && what != What.RESUME }
        if (what == What.DELETE_TASK) model.tasks.remove(task.id)
        return when {
            run == null -> null
            task.id !in stopped -> "its run goes on"
            else -> {
                phone.cancel(run)
                model.reached += Reached.RUN_TURNED_OFF
                ended(run, stopped = true)
            }
        }
    }

    /** A run starts: on its schedule, by Run now, or one that waits for its reply ([What.START]). */
    private suspend fun run(id: String, task: ModelTask?, action: Action): String? {
        val asked = phone.asked
        val runNow = action.what == What.RUN_NOW
        val may = task != null && (task.enabled || runNow) && phone.going?.taskId != id
        val answer = prepare(id, action.how)
        // The schedule's work keeps its id from one period to the next, and never runs twice at once.
        val workId = if (runNow || phone.going?.taskId == id) UUID.randomUUID() else UUID(0, all.indexOf(id).toLong())
        val run = phone.start(id, workId, runNow, wait = action.what == What.START && phone.going == null)
        run.answer = answer
        val chat = run.chat
        if (chat == null || task == null) return "it didn't start".takeIf { may } ?: "it started".takeIf { chat != null || phone.asked != asked }
        model.chats[chat] = ModelChat(chat, id).also { it.words += answer.word }
        var problem: String? = null
        if (run.job.isCompleted) {
            problem = ended(run)
        } else {
            phone.going = run
            model.running = chat
        }
        return "it started".takeIf { !may } ?: problem
    }

    private suspend fun finish(action: Action): String? {
        val run = phone.going ?: return null
        val answer = prepare(run.taskId, action.how)
        run.answer = answer
        model.chats[run.chat]?.words?.add(answer.word)
        phone.next = { Reply(ScriptedProvider.text("Done.")) }
        run.reply?.complete(answer.reply)
        run.job.join()
        return null
    }

    /** Sets what the model answers, by [how]. */
    private fun prepare(taskId: String, how: Int): Answer {
        val word = "word${++made}x"
        val says = SAYS[how % SAYS.size]
        val answer = Answer(says, word, if (says == Says.SAME_FILE) "notes/plan-${all.indexOf(taskId)}.md" else "notes/$word.md")
        phone.after = "Proposed $word"
        phone.next = { answer.reply }
        return answer
    }

    /** The run that waited for its reply ended meanwhile: finished, taken over, or its chat deleted. */
    suspend fun noteEnd(): String? = phone.going?.takeIf { it.job.isCompleted }?.let { ended(it) }

    /**
     * Notes how [run] ended, which its answer decides unless it was [stopped], and does the clean-up `ScheduledRun` starts
     * after it. One the user took over ends before the calls of its reply; a reply without any is still its result
     * (scheduled-runs.md, "Where it stops"). What is wrong with what it recorded or proposed, or null.
     */
    suspend fun ended(run: Going, stopped: Boolean = false): String? {
        if (model.running == run.chat) model.running = null
        if (phone.going === run) phone.going = null
        val chat = model.chats[run.chat]
        val answer = run.answer.takeUnless { stopped || chat == null || (run.takenOver && it?.path != null) }
        if (run.takenOver && answer == null) model.reached += Reached.RUN_TAKEN_OVER
        if (chat == null) model.reached += Reached.RUNNING_CHAT_DELETED
        if (chat?.locked == true && answer?.says == Says.NEWS) model.reached += Reached.NEWS_IN_LOCKED_CHAT
        val problem = chat?.let { proposed(it, run.taskId, answer?.path) }
        val task = model.tasks[run.taskId] ?: return problem
        val seen = model.seen(task, answer)
        val recorded = phone.outcome(run.workId)
        model.ended(task, run.chat.orEmpty(), seen)
        phone.inApp { retention.prune(run.taskId) }
        model.cleanUp(task)
        return problem ?: "the run is recorded as $recorded, expected $seen".takeIf { chat != null && recorded != seen }
    }

    /**
     * What the run in [chat] proposed is in the database: the file [path], unless its task already has that one waiting or it
     * was written since (a run may only propose a new file: needs-you.md, "Which tools may be proposed"). Nothing without a path.
     */
    private suspend fun proposed(chat: ModelChat, taskId: String, path: String?): String? {
        val again = model.proposals.values.any { it.task == taskId && it.path == path && it.waits(phone.now) }
        if (path != null && again) model.reached += Reached.SAME_FILE_AGAIN
        val new = phone.app.process.stored.proposalDao.observeOpen().first().filter { it.conversationId == chat.id && it.id !in model.proposals }
        new.forEach { model.proposals[it.id] = ModelProposal(it.id, chat.id, taskId, path, phone.now) }
        val expected = listOfNotNull(path.takeUnless { again || it in model.files })
        val right = new.size == expected.size && new.zip(expected).all { (row, file) -> "\"$file\"" in row.argumentsJson }
        return "the run proposed ${new.map { it.argumentsJson }}, expected $expected".takeIf { !right }
    }

    private companion object {
        val KEEP = listOf(1, 2, 0, 1, 1, 3)
        val SAYS = listOf(Says.NEWS, Says.NO_NEWS, Says.REFUSED, Says.SAME_FILE, Says.NO_NEWS, Says.NEW_FILE)
    }
}
