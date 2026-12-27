package dev.locus.core.data.repository

import dev.locus.core.agent.StaleChecks
import dev.locus.core.agent.TaskReceipts
import dev.locus.core.data.di.IoDispatcher
import dev.locus.core.database.HelperUsageRow
import dev.locus.core.database.ReceiptDao
import dev.locus.core.database.TaskRunDao
import dev.locus.core.database.TaskRunEntity
import dev.locus.core.database.UsageEventEntity
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.Message
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskReceipt
import dev.locus.core.model.TaskRecord
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.UsageSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Prices by (provider id, model id, when the request was sent) from models.dev, or null where unknown. */
typealias PriceLookup = (providerId: String?, model: String?, at: Long) -> ModelPrice?

/**
 * Everything a chat's receipts are computed from, apart from its messages and tracked changes (which
 * the chat screen already watches): task records, the audit log of the chat and its helpers, helpers'
 * and side requests, and model prices.
 */
data class ReceiptInputs(
    val records: List<TaskRecord> = emptyList(),
    val audit: List<AuditEntry> = emptyList(),
    val helpers: List<TaskReceipts.Helper> = emptyList(),
    val side: List<TaskReceipts.Usage> = emptyList(),
    val price: PriceLookup = { _, _, _ -> null },
    /** Every reply of the chat by message id, on any branch (Compare models writes two per message). */
    val replies: List<Pair<String, TaskReceipts.Usage>> = emptyList(),
    /**
     * The chat's project folder, whether commands' changes are tracked there and which commands weren't: what decides
     * whether a passing run is out of date (docs/design/task-receipt.md, "When a result is out of date").
     */
    val stale: StaleChecks.Scope = StaleChecks.Scope(),
    /** The chat's parked call while its approval can still be answered (`RunState.waitingCall`); it isn't stored, so the reader adds it. */
    val waitingCall: String? = null,
) {
    /** The receipts for the chat's shown branch [path], with [changes] from [ChangeRepository.observe]. */
    fun receipts(path: List<Message>, changes: List<TrackedChange>): List<TaskReceipt> {
        val shown = path.mapTo(HashSet()) { it.id }
        val others = replies.filter { (id, _) -> id !in shown }.map { it.second }
        val built = TaskReceipts.build(records, path, audit, standing(changes), helpers, side, price, others, CodeChanges.byTurn(changes), stale)
        return TaskReceipts.markWaiting(built, path, waitingCall)
    }

    companion object {
        /** Paths each turn changed that weren't undone, by turn id. */
        fun standing(changes: List<TrackedChange>): Map<String, List<String>> =
            changes.filter { !it.undone }.groupBy({ it.turnId }, { it.path })
    }
}

/**
 * Task records (database v14) and the receipts built from them; see docs/design/task-receipt.md. The
 * runner opens a record when a task starts and closes it with the outcome; nothing else is stored.
 * Recording never fails the task it describes.
 */
@Singleton
class TaskReceiptRepository @Inject constructor(
    private val runs: TaskRunDao,
    private val receiptDao: ReceiptDao,
    private val conversations: ConversationRepository,
    private val changes: ChangeRepository,
    private val settings: SettingsRepository,
    private val directory: ModelDirectory,
    @param:IoDispatcher private val io: CoroutineDispatcher,
    private val projects: ProjectRepository,
) {
    internal var clock: () -> Long = System::currentTimeMillis

    /**
     * Opens a record for a task starting now in [conversationId]; null if it couldn't be written. A Stop as it's written
     * still gives the caller its id: without it nobody would close the record before the next start (#873).
     */
    suspend fun begin(conversationId: String): String? = guarded {
        val id = UUID.randomUUID().toString()
        withContext(NonCancellable) { runs.insert(TaskRunEntity(id, conversationId, clock())) }
        id
    }

    /** Closes record [id] with how the task ended. Runs even while the caller is being cancelled. */
    suspend fun finish(id: String, outcome: TaskOutcome, detail: String? = null) {
        withContext(NonCancellable) { guarded { runs.finish(id, clock(), outcome.wire, detail?.take(MAX_DETAIL)) } }
    }

    /**
     * At startup: records still open belong to tasks the app was killed in the middle of (none run yet),
     * except those [running] says are going. They end now, as interrupted.
     */
    suspend fun closeInterrupted(running: (conversationId: String) -> Boolean) {
        val open = guarded { runs.open() }.orEmpty()
        open.filterNot { running(it.conversationId) }.forEach { finish(it.id, TaskOutcome.INTERRUPTED) }
    }

    /** What [conversationId]'s receipts are built from, live. */
    fun inputs(conversationId: String): Flow<ReceiptInputs> = combine(
        runs.observe(conversationId),
        receiptDao.observeAudit(conversationId),
        receiptDao.observeHelperUsage(conversationId),
        receiptDao.observeSideUsage(conversationId),
        prices(),
    ) { records, audit, helpers, side, price ->
        ReceiptInputs(records.map { it.toModel() }, audit.mapNotNull { it.toModel() }, helpers(helpers), side.map { it.toUsage() }, price)
    }.combine(receiptDao.observeReplyUsage(conversationId)) { inputs, replies ->
        inputs.copy(replies = replies.map { r -> r.id to TaskReceipts.Usage(r.providerId, r.model, usage(r.usageJson), r.createdAt, UsageSource.CHAT, r.fallbackFrom, totalMs = r.totalMs) })
    }.combine(staleScope(conversationId)) { inputs, stale -> inputs.copy(stale = stale) }
        // Only the latest matters, and each holds the chat's whole audit log: never queue them behind a slow reader.
        .flowOn(io).conflate()

    /**
     * The chat's project folder; whether its commands' changes are tracked ("Snapshot before shell commands", or a
     * linked machine's sync; the setting as it is now); and the commands whose snapshot was skipped. The project is
     * observed, not read again on every settings write. When it can't be read, nothing is judged ([StaleChecks.Scope.known]).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun staleScope(conversationId: String): Flow<StaleChecks.Scope> {
        val untracked = changes.observeNotes(conversationId).map { notes -> notes.values.flatten().mapTo(HashSet()) { it.callId } }
        return conversations.observe(conversationId).map { it?.projectId }.distinctUntilChanged().flatMapLatest { projectId ->
            if (projectId == null) untracked.map { StaleChecks.Scope(untrackedCalls = it) } else projectScope(projectId, untracked)
        }.distinctUntilChanged()
    }

    /** A project chat's [staleScope]: its project's folder (null when it can't be read) and this project's two settings. */
    private fun projectScope(projectId: String, untracked: Flow<Set<String>>): Flow<StaleChecks.Scope> = combine(
        projects.observe(projectId).map { p -> p?.folder?.trim('/') }.catch { emit(null) }.distinctUntilChanged(),
        settings.settings.map { s -> (projectId in s.shellSnapshotProjects) to (projectId in s.projectRemotes) }.distinctUntilChanged(),
        untracked,
    ) { folder, (snapshots, remote), calls ->
        StaleChecks.Scope(projectFolder = folder?.ifEmpty { null }, commandsTracked = snapshots || remote, untrackedCalls = calls, known = folder != null)
    }

    /**
     * The receipt of [conversationId]'s latest finished task (a scheduled run's notification); null when it has none.
     * [waitingCall]: the chat's parked call that still waits ([ReceiptInputs.waitingCall]).
     */
    suspend fun latest(conversationId: String, waitingCall: String? = null): TaskReceipt? = guarded {
        directory.index()
        val inputs = inputs(conversationId).first().copy(waitingCall = waitingCall)
        inputs.receipts(conversations.history(conversationId), changes.observe(conversationId).first()).lastOrNull()
    }

    /** Model prices as the budget uses them: from models.dev when the catalogue is on and loaded. */
    private fun prices(): Flow<PriceLookup> = combine(settings.settings, directory.catalog, ::priceLookup)

    private suspend fun <T> guarded(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // The chat was deleted meanwhile (the foreign key refuses the row), or the disk is full.
        null
    }

    private companion object {
        const val MAX_DETAIL = 2_000
        val json = Json { ignoreUnknownKeys = true }

        fun TaskRunEntity.toModel() = TaskRecord(id, conversationId, startedAt, endedAt, TaskOutcome.parse(outcome), detail)

        fun usage(text: String?): TokenUsage? = text?.let { runCatching { json.decodeFromString(TokenUsage.serializer(), it) }.getOrNull() }

        fun UsageEventEntity.toUsage() = TaskReceipts.Usage(providerId, model, usage(usageJson), createdAt, UsageSource.parse(source), totalMs = totalMs)

        fun helpers(rows: List<HelperUsageRow>): List<TaskReceipts.Helper> = rows.groupBy { it.conversationId }.map { (id, list) ->
            val first = list.first()
            TaskReceipts.Helper(
                conversationId = id,
                parentCallId = first.parentCallId,
                label = first.agentType ?: "helper",
                requests = list.map { TaskReceipts.Usage(it.providerId, it.model, usage(it.usageJson), it.createdAt, UsageSource.HELPER, totalMs = it.totalMs) },
            )
        }

        /** Rows with a decision this build doesn't know are left out. */
        fun dev.locus.core.database.AuditEntity.toModel(): AuditEntry? {
            val d = ApprovalDecision.entries.firstOrNull { it.name == decision } ?: return null
            return AuditEntry(id, conversationId, callId, toolName, argumentsJson, d, resultPreview, isError, startedAt, finishedAt)
        }
    }
}
