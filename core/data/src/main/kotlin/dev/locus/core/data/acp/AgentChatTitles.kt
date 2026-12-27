package dev.locus.core.data.acp

import dev.locus.core.data.agent.HelperModel
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.database.ConversationDao
import dev.locus.core.model.Conversation
import dev.locus.core.model.UsageSource
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The rules for naming an agent chat (docs/design/external-agents.md, "Titles"), as pure functions. The user's own
 * title always wins: Locus renames a chat only while its title is one Locus gave it by itself ([automatic]).
 */
object AgentTitles {
    /** What a chat made from a Locus chat starts as (ConversationRepository). */
    const val NEW_CHAT = "New chat"

    private const val TITLE_MAX = 60

    /** How many of the user's last messages a helper-model title reads, each cut to [PER_MESSAGE] characters. */
    private const val MESSAGES = 4
    private const val PER_MESSAGE = 500

    /**
     * Whether [current] is a title Locus gave the chat by itself, so a better one may replace it: the agent's name a
     * new chat starts with, [NEW_CHAT], the title last noted ([ExternalTitles.auto]), or, in a chat saved before
     * titles were noted, the first line of one of the user's messages (the name a first message gave). Anything else
     * is the user's rename, even when it repeats one of their messages.
     */
    fun automatic(current: String?, agentName: String, transcript: ExternalTranscript): Boolean {
        if (current.isNullOrBlank() || current in setOf(agentName, NEW_CHAT, transcript.titles.auto)) return true
        return transcript.titles.auto == null && transcript.items.any { it is ExternalItem.User && (firstLine(it.text) == current || it.attachments.firstOrNull()?.name == current) }
    }

    /**
     * The chat's name from what the user wrote ([userTexts], oldest first): the first line of the first message that
     * isn't small talk ([HelperModel.isSmallTalk]: "hi", "thanks"), else of the first message while that's all there
     * is. Null when there's nothing better to say (only small talk after the first message). A message that starts with
     * quoted passages (`>` lines, docs/design/quote-reply.md) is named from what follows them: the quote is the reply's.
     */
    fun fromUserWords(userTexts: List<String>): String? {
        val texts = userTexts.map { it.lines().dropWhile { line -> line.isBlank() || line.trimStart().startsWith(">") }.joinToString("\n").trim() }.filter { it.isNotEmpty() }
        val substantive = texts.firstOrNull { !HelperModel.isSmallTalk(it) }
        return (substantive ?: texts.singleOrNull())?.let(::firstLine)
    }

    /** An agent's title as Locus shows it: on one line, at most [TITLE_MAX] characters, cut at a word. */
    fun clean(title: String): String? {
        val line = title.replace(Regex("\\s+"), " ").trim()
        val cut = if (line.length <= TITLE_MAX) line else line.take(TITLE_MAX).substringBeforeLast(' ').ifBlank { line.take(TITLE_MAX) }
        return cut.trim().takeIf { it.isNotEmpty() }
    }

    /** The first line of [text], as a chat is named after its first message. */
    fun firstLine(text: String): String = HelperModel.fallbackTitle(text.trim())

    /** The user's messages in [transcript], oldest first. */
    fun userTexts(transcript: ExternalTranscript): List<String> = transcript.items.filterIsInstance<ExternalItem.User>().map { it.text }

    /**
     * The messages the user typed in Locus (they have a time), oldest first: not those an agent replayed from an
     * earlier session, which the agent wrote down and may have added to. Without the replies they quoted.
     */
    fun typedTexts(transcript: ExternalTranscript): List<String> =
        transcript.items.filterIsInstance<ExternalItem.User>().filter { it.at > 0 }.map { withoutQuotes(it.text) }

    /** [text] without its `>` lines: passages quoted from a reply aren't the user's words (docs/design/quote-reply.md). */
    private fun withoutQuotes(text: String): String = text.lines().filterNot { it.trimStart().startsWith(">") }.joinToString("\n").trim()

    /** The user's own words for a helper-model title: never the agent's replies, which may hold code or secrets. */
    fun userExcerpt(userTexts: List<String>): String =
        userTexts.filter { it.isNotBlank() }.takeLast(MESSAGES).joinToString("\n\n") { "User: " + it.trim().take(PER_MESSAGE) }
}

/**
 * Names agent chats (docs/design/external-agents.md, "Titles"), in this order of preference: the user's own title
 * (never replaced), the agent's ([AcpUpdate.Title], or its session list), a helper-model title from the user's own
 * messages when Settings allow one, and the first line of the user's first real request. Every rename is
 * conditional on the title it replaces ([ConversationDao.renameIf]), so a rename by the user meanwhile wins.
 */
@Singleton
class AgentChatTitles @Inject constructor(
    private val conversations: ConversationDao,
    private val settings: SettingsRepository,
    private val helper: HelperModel,
) {
    /** One naming at a time per chat: the read of the title, the note and the rename go together. Never held while an agent is asked. */
    private val locks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    private suspend fun <T> locked(chatId: String, block: suspend () -> T): T = locks.getOrPut(chatId) { Mutex() }.withLock { block() }

    /**
     * A chat saved before titles were noted ([ExternalTitles] all unset) opens: its title then is taken as Locus's, so
     * it isn't sent to the agent as the user's rename (it may be cut short) and the agent's title can replace it.
     */
    suspend fun adoptStored(session: ExternalAgentSession) = locked(session.chatId) {
        val current = conversations.get(session.chatId)?.title
        if (session.state.value.transcript.titles == ExternalTitles() && !current.isNullOrBlank()) session.noteTitle(current, fromAgent = false)
    }

    /**
     * Gives [chatId] back to Locus with [give], told how its title came about (from its open [session]; null when it
     * isn't open), with no naming in between. A title the agent wrote doesn't stay on a Locus chat, whose title later
     * chats see as the user's own words (docs/design/taint.md, "Text from coding agents").
     */
    suspend fun givingBack(chatId: String, session: ExternalAgentSession?, give: suspend (ExternalTitles?) -> Boolean): Boolean =
        locked(chatId) { give(session?.state?.value?.transcript?.titles) }

    /** Chat [chatId]'s title while it's an agent's; null once it's gone or given back to Locus ([givingBack]). */
    private suspend fun titleOf(chatId: String): String? =
        conversations.get(chatId)?.takeIf { it.agentType == Conversation.EXTERNAL_AGENT }?.title

    /** The agent named [session]'s session [title]: the chat takes it, unless the user named the chat. */
    suspend fun agentGave(session: ExternalAgentSession, title: String) {
        val name = AgentTitles.clean(title) ?: return
        rename(session, name, fromAgent = true)
    }

    /** The user sent a message: the chat is named after their first real request, unless the agent or the user named it. */
    suspend fun userSent(session: ExternalAgentSession) {
        val transcript = session.state.value.transcript
        if (transcript.titles.fromAgent) return
        val name = AgentTitles.fromUserWords(AgentTitles.userTexts(transcript)) ?: return
        rename(session, name, fromAgent = false)
    }

    /**
     * A turn ended: once, after the user's first real request, a helper-model title from the user's own messages
     * (never the agent's replies) when automatic titles are on and the user chose a helper model (Settings or the
     * project); never over the agent's title or the user's.
     */
    suspend fun afterTurn(session: ExternalAgentSession) {
        val s = settings.current()
        val transcript = session.state.value.transcript
        val texts = AgentTitles.typedTexts(transcript)
        val wanted = s.autoTitle && !transcript.titles.fromAgent && HelperModel.shouldTitle(texts, null) &&
            AgentTitles.automatic(conversations.get(session.chatId)?.title, session.spec.name, transcript)
        if (!wanted) return
        // No Locus chat model to fall back on: only a helper the user chose answers (null otherwise).
        helper.complete(
            null, HelperModel.titlePrompt(AgentTitles.userExcerpt(texts), s), maxOutputTokens = 60,
            source = UsageSource.TITLE, conversationId = session.chatId, quick = true,
        )?.let(HelperModel::cleanTitle)?.let { rename(session, it, fromAgent = false) }
    }

    /**
     * The chat's title is now [title]: when it's the user's own (not one Locus gave by itself) and the agent hasn't
     * stored it yet, it's sent to the agent (session/set_title, when the agent takes it). The title the agent stored,
     * if it normalised it, becomes the chat's, unless the user renamed the chat again or gave it back to Locus meanwhile.
     */
    suspend fun syncToAgent(session: ExternalAgentSession, title: String?) {
        val chatId = session.chatId
        val users = !title.isNullOrBlank() && locked(chatId) {
            val transcript = session.state.value.transcript
            // The chat's title now, not an older one the watcher saw: Locus may have renamed it twice meanwhile.
            title == titleOf(chatId) && title != transcript.titles.sent && !AgentTitles.automatic(title, session.spec.name, transcript)
        }
        // Not under the lock: an agent may take its time, and giving the chat back must not wait for it.
        val stored = if (users) session.pushTitle(title.orEmpty()) else null
        if (stored.isNullOrBlank() || stored == title) return
        // Still the user's title, as the agent spelled it.
        locked(chatId) { if (titleOf(chatId) == title) conversations.renameIf(chatId, title.orEmpty(), stored) }
    }

    /**
     * The agent's session list says a chat that isn't open is called [title]: it's renamed as [agentGave] would, from
     * its stored [transcript]. Returns the transcript with the title noted, to save; null when nothing changed.
     */
    suspend fun listedTitle(chatId: String, agentName: String, transcript: ExternalTranscript, title: String): ExternalTranscript? = locked(chatId) {
        val name = AgentTitles.clean(title)
        val current = titleOf(chatId)
        val noted = transcript.titles.auto == name && transcript.titles.fromAgent
        val renamed = name != null && current != null && !noted && AgentTitles.automatic(current, agentName, transcript) &&
            (current == name || conversations.renameIf(chatId, current, name) > 0)
        if (renamed) transcript.copy(titles = transcript.titles.copy(auto = name, fromAgent = true)) else null
    }

    /** [name] replaces the chat's title while that's one Locus gave by itself; noted as Locus's either way. */
    private suspend fun rename(session: ExternalAgentSession, name: String, fromAgent: Boolean) = locked(session.chatId) {
        val transcript = session.state.value.transcript
        val current = titleOf(session.chatId)
        // Read again here: the agent may have named the session while a helper title was on its way.
        val allowed = current != null && (fromAgent || !transcript.titles.fromAgent) && AgentTitles.automatic(current, session.spec.name, transcript)
        if (allowed) {
            // Noted first: the rename's echo must never read as the user's own title (it would be sent to the agent).
            val before = session.noteTitle(name, fromAgent)
            if (current != name && conversations.renameIf(session.chatId, current.orEmpty(), name) == 0) session.restoreTitles(name, before)
        }
    }
}
