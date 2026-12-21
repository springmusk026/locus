package dev.locus.core.data.needsyou

import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.agent.ProposalDraft
import dev.locus.core.agent.ProposalReceipt
import dev.locus.core.data.agent.ChatSlot
import dev.locus.core.data.agent.ProposalApprover
import dev.locus.core.data.agent.RunState
import dev.locus.core.database.ProposalDao
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher

internal val approverSettings = AppSettings(
    providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
    autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
)

internal const val PLAN_ARGS = """{"path":"notes/plan.md","content":"Buy milk"}"""

/** A proposal DAO whose writes notice cancellation, as Room's suspending queries do; [afterClaim] runs after a won claim. */
internal class CancellableProposalDao(private val dao: ProposalDao) : ProposalDao by dao {
    var afterClaim: suspend () -> Unit = {}

    override suspend fun claim(id: String, now: Long): Int = dao.claim(id, now).also { if (it == 1) afterClaim() }

    override suspend fun finish(id: String, status: String, outcome: String?): Int {
        currentCoroutineContext().ensureActive()
        return dao.finish(id, status, outcome)
    }
}

/**
 * A chat slot that runs the held block on its own supervisor, so a failure or cancellation reaches only the
 * caller's await. [before] runs inside the hold, before the block; [onUpdate] sees each state change.
 */
internal class TestSlot(
    test: TestScope,
    private val before: suspend () -> Unit = {},
    private val onUpdate: (TestSlot) -> Unit = {},
) : ChatSlot {
    private val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(test.testScheduler))

    // The block resumes on whichever thread its last suspension did (a tool's Dispatchers.IO check), so these are
    // read from that thread.
    @Volatile var held: Deferred<*>? = null
        private set

    @Volatile var updates = 0
        private set

    // Started only once [held] is set: an eager start could reach [onUpdate] before it is.
    override fun <T> hold(conversationId: String, block: suspend () -> T): Deferred<T> =
        scope.async(start = CoroutineStart.LAZY) { before(); block() }.also { held = it; it.start() }

    override fun update(conversationId: String, transform: (RunState) -> RunState) {
        updates++
        onUpdate(this)
    }
}

/** A graph with a chat, and an approver over it whose proposal writes notice cancellation. */
internal class ApproverFixture(val graph: TestGraph) {
    val dao = CancellableProposalDao(graph.database.proposalDao)
    val proposals = ProposalRepository(dao, { graph.proposalClock }, { java.util.UUID.randomUUID().toString() })
    val approver = ProposalApprover(proposals, graph.conversations, graph.settingsRepository, graph.tools, graph.projects, graph.library)

    suspend fun chat(projectId: String? = null, temporary: Boolean = false): String =
        graph.conversations.create(ScriptedProvider.config.id, projectId, temporary = temporary).id

    /** Records [tool] with [args] as proposed in [chat], as a scheduled run would. */
    suspend fun propose(
        chat: String,
        tool: String = "write_file",
        args: String = PLAN_ARGS,
        flags: Set<ApprovalFlag> = emptySet(),
    ): String {
        val draft = ProposalDraft(chat, "call-1", tool, args, "Do it", null, flags, emptySet(), null)
        return (proposals.record(ProposalOrigin("t", "Morning plan"), draft) as ProposalReceipt.Recorded).id
    }

    suspend fun proposal(id: String): Proposal = proposals.get(id)!!

    suspend fun lastTexts(chat: String): List<String> =
        graph.conversations.history(chat).lastOrNull()?.let(::texts).orEmpty()

    suspend fun history(chat: String): List<Message> = graph.conversations.history(chat)

    private fun texts(m: Message) = m.parts.filterIsInstance<Part.Text>().map { it.text }

    companion object {
        fun TestScope.approverFixture(settings: AppSettings = approverSettings) = ApproverFixture(TestGraph(backgroundScope, settings))
    }
}
