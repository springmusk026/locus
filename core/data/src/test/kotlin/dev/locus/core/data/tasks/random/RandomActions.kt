package dev.locus.core.data.tasks.random

import dev.locus.core.model.TaskConditions
import dev.locus.core.model.TaskNotify
import dev.locus.core.testing.ScriptedProvider
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.first
import java.util.UUID

/** What can happen. The first group is a task's, then Needs you's, a chat's and the phone's. */
internal enum class What {
    CREATE, EDIT, PAUSE, RESUME, DELETE_TASK, RUN, RUN_NOW, START, FINISH,
    APPROVE, DECLINE, DISMISS, ANSWER, READ, READ_ALL,
    NEW_CHAT, WRITE, ASK, RENAME, PIN, DRAFT, LOCK, UNLOCK, DELETE_CHAT,
    CLOCK, RESTART,
}

/** One action: [who] picks the task, chat or proposal it is for, [how] which kind of it. With nothing to pick from, nothing happens. */
internal data class Action(val what: What, val who: Int, val how: Int) {
    override fun toString() = "$what($who, $how)"
}

/** Does actions on [phone] as the user, WorkManager or Android would, and notes in [model] what they should leave. */
internal class RandomActions(private val phone: RandomPhone, private val model: RandomModel) {
    private val chats = ChatActions(phone, model)
    private val runs = RunActions(phone, model)
    private val needsYou = NeedsYouActions(phone, model)

    /** Does [action]; what went wrong doing it, or null. */
    suspend fun take(action: Action): String? {
        phone.now += SECOND
        phone.app.graph.proposalClock = phone.now
        val problem = when (action.what) {
            in What.CREATE..What.FINISH -> runs.take(action)
            in What.APPROVE..What.READ_ALL -> needsYou.take(action)
            in What.NEW_CHAT..What.DELETE_CHAT -> chats.take(action)
            What.CLOCK -> clock(action)
            else -> restart()
        }
        phone.settle()
        runs.noteEnd()
        return problem
    }

    /** Never while a run waits for its reply: its worker would have been stopped long before. */
    private suspend fun clock(action: Action): String? {
        if (phone.going == null) phone.move(MOVES[action.how % MOVES.size])
        model.clock(phone.now)
        return null
    }

    private suspend fun restart(): String? {
        val cut = phone.going
        val asked = phone.asked
        phone.restart {
            model.startup(phone.now)
            if (cut != null) runs.ended(cut)
        }
        model.tasks.values.forEach(model::cleanUp)
        return "a run that was cut off sent its prompt again".takeIf { phone.asked != asked }
    }

    private companion object {
        const val SECOND = 1_000L
        const val HOUR = 3_600 * SECOND
        val MOVES = listOf(HOUR, 30 * HOUR, 30 * HOUR, 8 * 24 * HOUR, 31 * 24 * HOUR)
    }
}

/** The one of [from] an action is for; null when there is none. */
internal fun <T> Action.of(from: Collection<T>): T? = if (from.isEmpty()) null else from.elementAt(who % from.size)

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
        val told = task.id in stopped
        if (what == What.DELETE_TASK) model.tasks.remove(task.id)
        if (run != null && told) {
            phone.cancel(run)
            ended(run)
        }
        return "its run goes on".takeIf { run != null && !told }
    }

    /** A run starts: on its schedule, by Run now, or one that waits for its reply ([What.START]). */
    private suspend fun run(id: String, task: ModelTask?, action: Action): String? {
        val asked = phone.asked
        val runNow = action.what == What.RUN_NOW
        val may = task != null && (task.enabled || runNow) && phone.going?.taskId != id
        val word = prepare(id, action.how)
        // The schedule's work keeps its id from one period to the next, and never runs twice at once.
        val workId = if (runNow || phone.going?.taskId == id) UUID.randomUUID() else UUID(0, all.indexOf(id).toLong())
        val run = phone.start(id, workId, runNow, wait = action.what == What.START && phone.going == null)
        val chat = run.chat
        if (chat == null || task == null) return "it didn't start".takeIf { may } ?: "it started".takeIf { chat != null || phone.asked != asked }
        model.chats[chat] = ModelChat(chat, id).also { it.words += word }
        if (run.job.isCompleted) {
            ended(run)
        } else {
            phone.going = run
            model.running = chat
        }
        val lost = run.job.isCompleted && action.how % ANSWERS == NEW_FILE && model.proposals.values.none { it.chat == chat }
        return "it started".takeIf { !may } ?: "what it proposed isn't waiting".takeIf { lost }
    }

    private suspend fun finish(action: Action): String? {
        val run = phone.going ?: return null
        val word = prepare(run.taskId, action.how)
        model.chats[run.chat]?.words?.add(word)
        val answer = phone.next()
        phone.next = { Reply(ScriptedProvider.text("Done.")) }
        run.reply?.complete(answer)
        run.job.join()
        return null
    }

    /** Sets what the model answers: news, no news, an error, or a file to write (twice the same one for a task). Returns the word in it. */
    private fun prepare(taskId: String, how: Int): String {
        val word = "word${++made}x"
        phone.after = "Proposed $word"
        val path = if (how % ANSWERS == SAME_FILE) "notes/plan-${all.indexOf(taskId)}.md" else "notes/$word.md"
        val reply = when (how % ANSWERS) {
            0 -> Reply(ScriptedProvider.text("News $word"))
            1, 4 -> Reply(ScriptedProvider.text("Nothing $word\nNO_NEWS"))
            2 -> Reply("""{"error":{"message":"refused $word"}}""", HttpStatusCode.BadRequest)
            else -> Reply(ScriptedProvider.toolCall("call-$word", "write_file", """{"path":"$path","content":"x"}"""))
        }
        phone.next = { reply }
        return word
    }

    /** The run that waited for its reply ended meanwhile: finished, taken over, or its chat deleted. */
    suspend fun noteEnd() {
        val run = phone.going?.takeIf { it.job.isCompleted } ?: return
        ended(run)
    }

    /** Notes how [run] ended, and does the clean-up `ScheduledRun` starts after it. */
    suspend fun ended(run: Going) {
        if (model.running == run.chat) model.running = null
        if (phone.going === run) phone.going = null
        val chat = run.chat ?: return
        val now = phone.now
        val kept = model.proposals.keys
        phone.app.process.stored.proposalDao.observeOpen().first().filter { it.conversationId == chat && it.id !in kept }
            .forEach { model.proposals[it.id] = ModelProposal(it.id, chat, now) }
        val task = model.tasks[run.taskId] ?: return
        model.ended(task, chat, phone.outcome(run.workId))
        phone.inApp { retention.prune(run.taskId) }
        model.cleanUp(task)
    }

    private companion object {
        val KEEP = listOf(1, 2, 0, 1, 1, 3)
        const val ANSWERS = 6
        const val SAME_FILE = 3
        const val NEW_FILE = 5
    }
}
