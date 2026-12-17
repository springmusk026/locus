package dev.locus.core.data.acp

import dev.locus.core.data.repository.ProjectRepository
import dev.locus.core.database.ConversationDao
import dev.locus.core.model.TaskOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * The work around an agent chat's turn that Locus does for its own chats (docs/design/external-agents.md, "After a
 * turn"): the chat's title ([AgentChatTitles]), a receipt per turn with the cost the agent reported ([AgentTurns]),
 * and the project sorted as recent. Everything stays on the phone except a helper-model title, which reads only the
 * user's own messages; nothing the agent wrote goes to another provider.
 */
internal class AgentChatExtras(
    private val titles: AgentChatTitles,
    private val turns: AgentTurns,
    private val projects: ProjectRepository,
    private val conversations: ConversationDao,
    private val scope: CoroutineScope,
) : ExternalSessionEvents {
    /** Each running turn, by its number: its record being written, and the session's usage when it started. */
    private val running = ConcurrentHashMap<Long, Pair<Deferred<String?>, ExternalUsage?>>()

    override fun sent(session: ExternalAgentSession) {
        scope.launch {
            titles.userSent(session)
            touchProject(session.chatId)
        }
    }

    override fun titled(session: ExternalAgentSession, title: String) {
        scope.launch { titles.agentGave(session, title) }
    }

    override fun turnStarted(session: ExternalAgentSession, turn: Long, turnKey: String?, usage: ExternalUsage?) {
        running[turn] = scope.async { turns.begin(session.chatId, turnKey) } to usage
    }

    override fun turnEnded(session: ExternalAgentSession, turn: Long, outcome: TaskOutcome, detail: String?, usage: ExternalUsage?) {
        val (record, before) = running.remove(turn) ?: return
        scope.launch {
            record.await()?.let { turns.finish(it, outcome, detail, AgentTurns.costOf(before, usage)) }
            if (outcome == TaskOutcome.DONE) titles.afterTurn(session)
        }
    }

    /**
     * Keeps the agent's own name for the session in step with the user's renames while [session] lives: each time the
     * title changes or the session opens with an agent that takes titles ([AcpAgentInfo.setTitle]).
     */
    fun watch(session: ExternalAgentSession) {
        session.launchWhileOpen {
            titles.adoptStored(session)
            val live = session.state.map { s -> s.agent?.setTitle == true && (s.phase is ExternalPhase.Ready || s.phase is ExternalPhase.Working) }
            combine(conversations.observe(session.chatId).map { it?.title }, live) { title, open -> title to open }
                .distinctUntilChanged()
                .collect { (title, open) -> if (open) titles.syncToAgent(session, title) }
        }
    }

    /** The chat's project sorts as recent (projects list, home), as a Locus chat's does when it's written in. */
    suspend fun touchProject(chatId: String) {
        conversations.get(chatId)?.projectId?.let { projects.touch(it) }
    }
}
