package dev.locus.core.data.acp

import dev.locus.core.database.AgentSpendRow
import dev.locus.core.database.TaskRunDao
import dev.locus.core.database.TaskRunEntity
import dev.locus.core.model.TaskOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One coding-agent turn as its receipt shows it (docs/design/external-agents.md, "After a turn"): when it ran,
 * how it ended, and the cost the agent reported for it. [turnKey] is the user's message it answered.
 */
data class AgentTurnRecord(
    val id: String,
    val turnKey: String?,
    val startedAt: Long,
    val endedAt: Long?,
    val outcome: TaskOutcome?,
    val detail: String?,
    val cost: Double?,
    val currency: String?,
) {
    val durationMs: Long? get() = endedAt?.let { it - startedAt }
}

/** What one coding agent reported its turns cost over a period, in one currency ([AgentTurns.spend]). */
data class AgentSpend(val agentId: String, val currency: String?, val cost: Double, val turns: Int)

/**
 * The record of each coding-agent turn, in the table Locus's own task receipts use (`task_runs`): opened when a
 * turn starts, closed with its outcome and reported cost. A turn's cost is kept apart from Locus's provider spend:
 * it's the agent's own bill. Recording never fails the turn it describes. UI only: never sent to a model.
 */
@Singleton
class AgentTurns @Inject constructor(private val runs: TaskRunDao) {
    /** Stamps records; tests move it. */
    var clock: () -> Long = System::currentTimeMillis

    /** Opens a record for chat [chatId]'s turn answering [turnKey]; null if it couldn't be written (the chat is gone). */
    suspend fun begin(chatId: String, turnKey: String?): String? = guarded {
        val id = UUID.randomUUID().toString()
        runs.insert(TaskRunEntity(id, chatId, clock(), turnKey = turnKey))
        id
    }

    /** Closes record [id] with [outcome] and the turn's [cost] (see [costOf]); runs even while the caller is cancelled. */
    suspend fun finish(id: String, outcome: TaskOutcome, detail: String?, cost: Pair<Double, String?>?) {
        withContext(NonCancellable) {
            guarded { runs.finishTurn(id, clock(), outcome.wire, detail?.take(MAX_DETAIL), cost?.first, cost?.second) }
        }
    }

    /** Chat [chatId]'s turns, oldest first. */
    fun observe(chatId: String): Flow<List<AgentTurnRecord>> = runs.observe(chatId).map { rows -> rows.map { it.toRecord() } }

    /** What each agent reported since [from], by currency, largest first. */
    fun spend(from: Long): Flow<List<AgentSpend>> = runs.observeAgentSpend(from).map { rows -> rows.map { it.toSpend() } }

    private suspend fun <T> guarded(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // The chat was deleted meanwhile (the foreign key refuses the row), or the disk is full.
        null
    }

    companion object {
        private const val MAX_DETAIL = 2_000

        /**
         * The cost of one turn from the session's cost as the agent reported it [before] and [after] (ACP's usage_update
         * `cost` is the session's total so far): the difference, in [after]'s currency. Null when the agent reported no
         * cost after the turn, or nothing changed. A first report counts whole; a total that went down or changed
         * currency (a new session) counts as the new total.
         */
        fun costOf(before: ExternalUsage?, after: ExternalUsage?): Pair<Double, String?>? {
            val total = after?.cost ?: return null
            val previous = before?.cost?.takeIf { before.currency == after.currency && it <= total } ?: 0.0
            val delta = total - previous
            return if (delta > 0) delta to after.currency else null
        }

        private fun TaskRunEntity.toRecord() = AgentTurnRecord(id, turnKey, startedAt, endedAt, TaskOutcome.parse(outcome), detail, cost, currency)

        private fun AgentSpendRow.toSpend() = AgentSpend(agentId, currency, cost, turns)
    }
}
