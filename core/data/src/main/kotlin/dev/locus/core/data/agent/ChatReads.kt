package dev.locus.core.data.agent

import dev.locus.core.agent.Taint
import dev.locus.core.agent.trustedUserMessages
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ToolCatalog

/**
 * What a chat's history says about sending from it to the user's channels, read the same way wherever that happens
 * outside a running step ([AgentRunner.forChannels], and Run anyway on an idle chat in [ReviewerOverrides]): the
 * outside content and private data it read ([sources], [privateReads]), and the hosts its user named in it or set up
 * in Locus ([trusted]).
 */
internal class ChatReads(val sources: Set<String>, val privateReads: Set<String>, val trusted: Set<String>) {
    /** Whether the chat read outside content or private data. */
    val tainted: Boolean get() = sources.isNotEmpty() || privateReads.isNotEmpty()

    companion object {
        suspend fun of(conversationId: String, conversations: ConversationRepository, settings: SettingsRepository, tools: ToolCatalog): ChatReads {
            val history = conversations.history(conversationId)
            val trusted = Taint.hostsIn(trustedUserMessages(history, limit = Int.MAX_VALUE)) +
                tools.userHosts(settings.current()) + tools.addressBarHosts(conversationId)
            return ChatReads(Taint.sourcesIn(history), Taint.privateReadsIn(history), trusted)
        }
    }
}
