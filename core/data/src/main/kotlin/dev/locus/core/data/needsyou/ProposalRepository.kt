package dev.locus.core.data.needsyou

import dev.locus.core.agent.ProposalDraft
import dev.locus.core.agent.ProposalReceipt
import dev.locus.core.agent.ProposalSink
import dev.locus.core.agent.Proposals
import dev.locus.core.database.ProposalDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Proposals from unattended runs (docs/design/needs-you.md): recorded by a run, listed in Needs you, and moved on
 * by the user. Every change of state is one guarded statement ([dev.locus.core.database.CLAIM_PROPOSAL] and the
 * DAO's updates), so a proposal runs at most once whatever taps, notifications or restarts happen.
 */
@Singleton
class ProposalRepository(
    private val dao: ProposalDao,
    private val clock: () -> Long,
    private val ids: () -> String,
) {
    @Inject constructor(dao: ProposalDao) : this(dao, System::currentTimeMillis, { UUID.randomUUID().toString() })

    /** Every proposal not dismissed and not settled (done or declined), newest first. */
    val open: Flow<List<Proposal>> = dao.observeOpen().map { rows -> rows.map(Proposal::of) }

    /** The sink an unattended run of [origin] records into. */
    fun sink(origin: ProposalOrigin): ProposalSink = ProposalSink { draft -> record(origin, draft) }

    suspend fun record(origin: ProposalOrigin, draft: ProposalDraft): ProposalReceipt {
        val now = clock()
        // The same call still waiting, from this run or an earlier run of the same task: one card, so it can't be approved twice.
        dao.pendingDuplicate(draft.conversationId, origin.taskId, draft.toolName, draft.argumentsJson, now)
            ?.let { return ProposalReceipt.Recorded(it, duplicate = true) }
        if (dao.pendingCount(now) >= Proposals.MAX_PENDING) {
            return ProposalReceipt.Refused("${Proposals.MAX_PENDING} proposals are already waiting for the user, the most Locus keeps.")
        }
        val id = ids()
        dao.insert(Proposal.entity(id, draft, origin, now, now + Proposals.EXPIRY_MS))
        return ProposalReceipt.Recorded(id)
    }

    /**
     * Whether chat [conversationId] proposed anything at or after [since] that still waits: a run that just proposed
     * (TaskWorker folds that run's result notification into Needs you's). Another run's proposals don't count.
     */
    suspend fun proposedIn(conversationId: String, since: Long): Boolean {
        val now = clock()
        return open.first().any { it.conversationId == conversationId && it.approvable(now) && it.createdAt >= since }
    }

    /** The time proposals are stamped and expired by. */
    fun now(): Long = clock()

    suspend fun get(id: String): Proposal? = dao.get(id)?.let(Proposal::of)

    /** Takes [id] to run it: true for exactly one caller, and only while it's waiting and not expired. */
    suspend fun claim(id: String): Boolean = dao.claim(id, clock()) == 1

    /** How a claimed proposal went. */
    suspend fun finish(id: String, ran: Boolean, outcome: String) {
        dao.finish(id, if (ran) ProposalStatus.DONE.name else ProposalStatus.FAILED.name, outcome.take(500))
    }

    /** Declines a waiting one; false when it had already been decided. */
    suspend fun decline(id: String): Boolean = dao.decline(id, clock()) == 1

    /** Clears it from Needs you (an expired, failed, interrupted or restored one). */
    suspend fun dismiss(id: String) {
        dao.dismiss(id)
    }

    /**
     * At startup: a proposal a dead process was running is never run again, and ones made more than [KEEP_SETTLED_MS]
     * ago (all expired by then, so none can run) are deleted, so the table doesn't grow with every run.
     */
    suspend fun recoverInterrupted() {
        dao.interruptRunning("Locus was closed while it ran, so it may or may not have happened.")
        dao.pruneSettled(clock() - KEEP_SETTLED_MS)
    }

    companion object {
        /** How long a proposal is kept: well past the 7-day expiry, so nothing that could still run goes. */
        const val KEEP_SETTLED_MS = 30L * 24 * 60 * 60 * 1000
    }
}
