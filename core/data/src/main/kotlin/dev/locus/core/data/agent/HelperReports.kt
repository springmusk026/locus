package dev.locus.core.data.agent

import dev.locus.core.agent.tools.SubagentEngine.FinishedReport
import dev.locus.core.model.Message
import dev.locus.core.model.Role
import java.util.concurrent.ConcurrentHashMap

/**
 * Finished background helpers' reports that outlive the process (#857, docs/design/subagents.md, "Reports across a
 * restart"), so a report nobody had collected when Locus died still reaches its chat, exactly once.
 *
 * The engine keeps one as the helper finishes ([keep]), before its status is saved. It goes when it's spoken for: a
 * tool result holding it is stored in the chat ([storedIn]: `agent_wait`, `agent_status` or `agent_cancel` handed it
 * out, [collected] names that call), or the runner delivers it as a note: it names the message first ([claim]),
 * stores it, then drops the record ([drop]). A helper continued with `agent_send` drops its earlier one. Startup
 * recovery reads what's left ([load], [HelperReportRecovery]).
 *
 * Which helpers have a record is also kept in memory, so a stored tool result costs no disk work when none has.
 */
internal class HelperReports(private val files: HelperReportFiles) {
    private val saved = ConcurrentHashMap<String, SavedHelperReport>()

    /**
     * Reports saved before a restart whose chat something held at startup (a parked card, a run or a hold waiting for
     * recovery), by chat: whoever ends that hold delivers them ([takeLater]).
     */
    private val later = ConcurrentHashMap<String, List<String>>()

    /** Saves [record]; false when the disk refused (the report still arrives from memory, as before). */
    fun keep(record: SavedHelperReport): Boolean = files.write(record).also { written -> if (written) saved[record.agentId] = record }

    /** Every saved record, for startup recovery; files nothing leads to any more go first ([HelperReportFiles.sweep]). */
    fun load(): List<SavedHelperReport> {
        files.sweep()
        return files.load().onEach { saved[it.agentId] = it }
    }

    /** The note holding [agentIds]' reports will be message [messageId]: a restart that finds it knows they arrived. */
    fun claim(agentIds: Collection<String>, messageId: String) = update(agentIds) { it.copy(messageId = messageId) }

    /** The parent's call [callId] handed out [agentIds]' reports: its stored result is them, even cut short. */
    fun collected(callId: String, agentIds: Collection<String>) = update(agentIds) { it.copy(collectedBy = callId) }

    /** [agentIds]' reports are in their chat (or no longer the ones to deliver): their records go, here and in [later]. */
    fun drop(agentIds: Collection<String>) {
        if (later.isNotEmpty()) later.replaceAll { _, ids -> ids - agentIds.toSet() }
        for (id in agentIds) if (saved.remove(id) != null) files.delete(id)
    }

    /** Chats [chatIds] are deleted: their helpers' records go with them (#852), those saved by an earlier process and not read back yet included. False when one couldn't be deleted. */
    fun forget(chatIds: Collection<String>): Boolean {
        chatIds.forEach(later::remove)
        val gone = (saved.values + files.load()).filter { it.chatId in chatIds }.map { it.agentId }.distinct()
        drop(gone)
        return gone.map(files::delete).all { it }
    }

    /**
     * [message] was stored: a tool result in it that holds a saved report's tag, or that answers the call which handed it
     * out and holds a report (a long result may have lost that one's part in the middle), collected that report.
     */
    fun storedIn(message: Message) {
        if (saved.isEmpty() || message.role != Role.TOOL) return
        val results = message.toolResults.filter { REPORT_TAG in it.content }
        val collected = saved.values.filter { r ->
            r.chatId == message.conversationId && results.any { holdsReport(it.content, r.agentId) || it.callId == r.collectedBy }
        }
        drop(collected.map { it.agentId })
    }

    /** At startup: [records] wait for whatever holds chat [chatId]'s slot to end. */
    fun keepForLater(chatId: String, records: List<SavedHelperReport>) {
        later.merge(chatId, records.map { it.agentId }) { old, new -> (old + new).distinct() }
    }

    fun hasLater(chatId: String): Boolean = later[chatId].orEmpty().any(saved::containsKey)

    /** The reports [keepForLater] kept for [chatId] and still saved, oldest first; taken once. */
    fun takeLater(chatId: String): List<FinishedReport> =
        later.remove(chatId).orEmpty().mapNotNull { saved[it] }.sortedBy { it.finishedAt }.map { FinishedReport(it.agentId, it.report) }

    /** Rewrites [agentIds]' records with [change]; kept in memory even when the disk refuses. */
    private fun update(agentIds: Collection<String>, change: (SavedHelperReport) -> SavedHelperReport) {
        for (id in agentIds) {
            val changed = saved[id]?.let(change) ?: continue
            saved[id] = changed
            files.write(changed)
        }
    }
}
