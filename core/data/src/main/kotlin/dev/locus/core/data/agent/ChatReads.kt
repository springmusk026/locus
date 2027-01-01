package dev.locus.core.data.agent

import dev.locus.core.agent.LeftOut
import dev.locus.core.agent.Taint
import dev.locus.core.agent.TaintSeed
import dev.locus.core.agent.trustedUserMessages
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ToolCatalog

/**
 * What a chat's history says about sending from it to the user's channels, read the same way wherever that happens
 * outside a running step ([AgentRunner.forChannels], and Run anyway on an idle chat in [ReviewerOverrides]): the
 * outside content and private data it read ([sources], [privateReads]), and the hosts its user named in it or set up
 * in Locus ([trusted]). [fromOutside]: what counts for the files it writes ([Taint.outsideFor]).
 */
internal class ChatReads(val sources: Set<String>, val privateReads: Set<String>, val trusted: Set<String>, val fromOutside: Set<String>) {
    /** The taint a call run for this chat outside a run starts with. */
    fun seed() = TaintSeed(sources, trusted, privateReads, fromOutside)

    companion object {
        suspend fun of(conversationId: String, conversations: ConversationRepository, settings: SettingsRepository, tools: ToolCatalog): ChatReads {
            val history = conversations.history(conversationId)
            val trusted = Taint.hostsIn(trustedUserMessages(LeftOut.standing(history, settings.current().leftOut[conversationId]), limit = Int.MAX_VALUE)) +
                tools.userHosts(settings.current()) + tools.addressBarHosts(conversationId)
            return ChatReads(Taint.sourcesIn(history), Taint.privateReadsIn(history), trusted, Taint.outsideFor(history))
        }
    }
}
