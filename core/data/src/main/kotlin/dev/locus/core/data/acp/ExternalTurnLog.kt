package dev.locus.core.data.acp

import dev.locus.core.model.TaskOutcome
import java.util.concurrent.atomic.AtomicLong

/**
 * Each session/prompt of [session] told to [events] as a turn with its own id and outcome (docs/design/external-agents.md,
 * "After a turn"): a queue sent after a turn is a turn of its own, with its own receipt.
 */
internal class ExternalTurnLog(private val session: ExternalAgentSession, private val events: ExternalSessionEvents) {
    /** The turn running now (or last), and the one Stop was pressed in: however that turn ends, the user stopped it. */
    @Volatile private var current = 0L
    @Volatile private var stopped = -1L

    /** A new turn's id, told with the user's message it answers (the last bubble: a queue's last). */
    fun start(state: ExternalChatState): Long {
        val turn = ids.incrementAndGet()
        current = turn
        events.turnStarted(session, turn, state.transcript.turnKey, state.transcript.usage)
        return turn
    }

    /** The user pressed Stop in the turn running now. */
    fun stopPressed() {
        stopped = current
    }

    /** Turn [turn] ended as [end] (or cut off when nothing set it), told with [usage] as reported by then. */
    fun ended(turn: Long, end: Pair<TaskOutcome, String?>, usage: ExternalUsage?) {
        // A turn cut off after the user pressed Stop was stopped.
        val (outcome, detail) = if (stopped == turn && end.first == TaskOutcome.INTERRUPTED) TaskOutcome.STOPPED to null else end
        events.turnEnded(session, turn, outcome, detail, usage)
    }

    /** A turn whose connection ended under it: stopped when the user's Stop had to end the program, else failed. */
    fun closed(turn: Long): Pair<TaskOutcome, String?> = if (stopped == turn) TaskOutcome.STOPPED to null else TaskOutcome.FAILED to CONNECTION_ENDED

    companion object {
        /** Numbers turns across every session, so a closed session's late turn end can't match a new session's turn. */
        private val ids = AtomicLong()

        /** The receipt's words for a turn whose connection ended under it. */
        private const val CONNECTION_ENDED = "The agent's connection ended."

        /** How a turn the agent ended with [stop] went, for its receipt. */
        fun outcomeOf(stop: AcpStopReason): TaskOutcome = when (stop) {
            AcpStopReason.END_TURN -> TaskOutcome.DONE
            AcpStopReason.CANCELLED -> TaskOutcome.STOPPED
            AcpStopReason.REFUSAL -> TaskOutcome.REFUSED
            AcpStopReason.MAX_TOKENS, AcpStopReason.MAX_TURN_REQUESTS -> TaskOutcome.STEP_LIMIT
        }
    }
}
