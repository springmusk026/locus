package dev.locus.core.data.acp

import dev.locus.core.data.repository.ProjectRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.ExternalAgentChatDao
import dev.locus.core.database.ExternalAgentChatEntity
import dev.locus.core.model.Conversation
import java.util.UUID

/** The one change "Continue on…" ([AgentMoves]) makes to the user's chats: the new chat and the old one's mark, stored together. */
internal class ChatHandover(
    private val dao: ExternalAgentChatDao,
    private val conversations: ConversationDao,
    private val projects: ProjectRepository,
    private val settings: SettingsRepository,
    private val transcripts: ExternalTranscriptRows,
) {
    /** The project chat [chatId] is in. */
    suspend fun projectOf(chatId: String): String? = conversations.get(chatId)?.projectId

    /**
     * [session]'s work goes on in a new chat with the same agent at [place], which starts from [note]. [marked] is told
     * once both are stored. Returns the new chat's id.
     */
    suspend fun store(session: ExternalAgentSession, place: AgentPlace, note: String, mayStillRun: Boolean, marked: () -> Unit): String {
        val s = settings.current()
        val old = conversations.get(session.chatId) ?: throw AgentRefusedException("The chat is gone.")
        val project = projects.get(old.projectId)
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val from = ExternalItem.Handoff("", session.chatId, from = true, (session.where as? ExternalWhere.Ssh)?.hostLabel, note, mayStillRun = mayStillRun)
        val start = ExternalTranscript(titles = session.state.value.transcript.titles.copy(sent = null)).add({ from.copy(key = it) }, "m")
        val chat = ConversationEntity(
            id = id, title = old.title, providerId = null, systemPrompt = "", createdAt = now, updatedAt = now,
            hidden = true, agentType = Conversation.EXTERNAL_AGENT, projectId = project?.id,
        )
        val row = ExternalAgentChatEntity(id, session.spec.id, place.hostId, place.sessionFolder(s, old.projectId, project?.folder), null, start.encode(), now, now)
        val to = ExternalItem.Handoff("", id, from = false, place.hostId?.let { h -> s.sshHosts.firstOrNull { it.id == h }?.alias }, mayStillRun = mayStillRun)
        session.move.ended(to) { transcript ->
            dao.continueIn(chat, row, session.chatId, transcripts.fitted(session.chatId, transcript))
            marked()
        }
        project?.let { projects.touch(it.id) }
        return id
    }
}
