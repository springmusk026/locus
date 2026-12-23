package dev.locus.core.data.repository

import dev.locus.core.browser.AgentBrowser
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.export.ShareCopies
import dev.locus.core.data.lock.AppLock
import javax.inject.Inject

/**
 * Deletes one chat the way the chat list does (#338), for the list and for a task's run-chat retention
 * (docs/design/scheduled-runs.md, "Run chats"): its run and helpers stop first, then its rows go with its helper
 * chats, approvals and kept browser pages ([ConversationRepository.delete]), and nothing of it stays in the
 * runner, the browser, the drafts or the locked set. Launcher shortcuts follow the chat list on their own. An
 * external agent's chat goes through [ExternalAgents], which stops its agent first. The chat's shared copies waiting
 * in cache/exports ([ShareCopies.forget]) go too; those young enough for another app to be reading them
 * ([ShareCopies.READ_GRACE_MS]) go once they're past it (#747); other chats' copies stay (#713). Null dependencies are left out (tests that don't
 * need them).
 */
class ChatDeleter @Inject constructor(
    private val conversations: ConversationRepository,
    private val runner: AgentRunner,
    private val browser: AgentBrowser?,
    private val drafts: ChatDrafts?,
    private val external: ExternalAgents?,
    private val appLock: AppLock?,
    private val shareCopies: ShareCopies? = null,
    /** The quotes waiting in its composer (docs/design/quote-reply.md), part of its draft. */
    private val quotes: QuoteDrafts? = null,
    /**
     * Connector pictures (docs/design/mcp-connectors.md, "Pictures in replies"): an agent's chat is deleted by
     * [ExternalAgents], not through [ConversationRepository.forgetDeleted], so the sweep is started here.
     */
    private val connectorImages: dev.locus.core.data.mcp.ConnectorImages? = null,
) {
    /** Deletes chat [id]; [external] says it is a coding agent's chat ([dev.locus.core.model.Conversation.external]). */
    suspend fun delete(id: String, external: Boolean) {
        val agents = this.external
        if (agents != null && external) {
            agents.delete(id)
            conversations.forgetBackupUse(listOf(id))
            connectorImages?.sweepSoon()
        } else {
            runner.forget(id)
            browser?.forget(id)
            conversations.delete(id)
        }
        drafts?.clear(id)
        quotes?.clear(id)
        appLock?.forgetChat(id)
        shareCopies?.forget(listOf(id))
    }

    /**
     * Run-chat retention's delete (docs/design/scheduled-runs.md, "Run chats"): those of [ids] that are still task
     * [taskId]'s untouched run chats when their rows go (checked in the delete's own transaction), in one transaction,
     * with what [delete] cleans. The runner and the browser are asked to forget only the chats they hold anything of:
     * most old run chats have nothing there, and a thousand of them then cost one statement, not a thousand stops and
     * main-thread hops. Forgotten after the rows go, so a chat that turned out not to go is never stopped. Returns
     * the chats deleted, helpers included.
     */
    suspend fun deleteRunChats(taskId: String, ids: List<String>): List<String> {
        if (ids.isEmpty()) return emptyList()
        val gone = conversations.deleteRunChats(taskId, ids)
        for (id in gone) {
            if (runner.knows(id)) runner.forget(id)
            if (browser?.knows(id) == true) browser.forget(id)
            if (drafts?.get(id) != null) drafts.clear(id)
            if (quotes?.has(id) == true) quotes.clear(id)
            appLock?.forgetChat(id)
        }
        if (gone.isNotEmpty()) shareCopies?.forget(gone)
        return gone
    }
}
