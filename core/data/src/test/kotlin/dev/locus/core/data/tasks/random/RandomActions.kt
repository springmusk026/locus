package dev.locus.core.data.tasks.random

/** What can happen. The first group is a task's, then Needs you's, a chat's and the phone's. */
internal enum class What {
    CREATE, EDIT, PAUSE, RESUME, DELETE_TASK, RUN, RUN_NOW, START, FINISH,
    APPROVE, DECLINE, DISMISS, ANSWER, READ, READ_ALL,
    NEW_CHAT, WRITE, ASK, RENAME, PIN, DRAFT, LOCK, UNLOCK, DELETE_CHAT,
    CLOCK, RESTART,
}

/**
 * One action: [who] picks the task, chat or proposal it is for ([NEWEST]: the one made last), [how] which kind of it. With
 * nothing to pick from, nothing happens.
 */
internal data class Action(val what: What, val who: Int, val how: Int) {
    override fun toString() = "$what(${if (who == NEWEST) "newest" else "$who"}, $how)"

    companion object {
        const val NEWEST = -1
    }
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
        return problem ?: runs.noteEnd()
    }

    /** A run that waits for its reply gets it first: its worker would have been stopped long before the clock is there. */
    private suspend fun clock(action: Action): String? {
        val problem = phone.going?.let { runs.take(Action(What.FINISH, action.who, action.how)) ?: runs.noteEnd() }
        phone.move(MOVES[action.how % MOVES.size])
        model.clock(phone.now)
        return problem
    }

    private suspend fun restart(): String? {
        val cut = phone.going
        val asked = phone.asked
        var problem: String? = null
        phone.restart {
            model.startup(phone.now)
            if (cut != null) problem = runs.ended(cut, stopped = true)
        }
        if (cut != null) model.reached += Reached.RUN_CUT_OFF
        model.tasks.values.forEach(model::cleanUp)
        return "a run that was cut off sent its prompt again".takeIf { phone.asked != asked } ?: problem
    }

    private companion object {
        const val SECOND = 1_000L
        const val HOUR = 3_600 * SECOND
        val MOVES = listOf(HOUR, 30 * HOUR, 30 * HOUR, 8 * 24 * HOUR, 31 * 24 * HOUR)
    }
}

/** The one of [from] an action is for; null when there is none. */
internal fun <T> Action.of(from: Collection<T>): T? = when {
    from.isEmpty() -> null
    who == Action.NEWEST -> from.last()
    else -> from.elementAt(who % from.size)
}
