package dev.locus.core.data.agent

import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role

/**
 * At startup (#857): which saved helper reports ([HelperReports]) still have to reach their chat. A record goes when
 * its chat is gone, when the note it was being delivered with is stored (on any branch), or when the chat already has
 * that report from the time the helper finished on: a tool result holding it (or answering the call that handed it out,
 * with a report in it), or a note holding it (stored before its id could be saved). Recovery's own answer to a
 * cut-off call holds no report, so it doesn't count. Only chats that have a record are read. One record that can't be
 * checked stays for the next start; the others still go.
 */
internal class HelperReportRecovery(private val conversations: ConversationRepository, private val reports: HelperReports) {
    /** The reports still due, by chat, oldest first. */
    suspend fun due(records: List<SavedHelperReport>): Map<String, List<SavedHelperReport>> {
        val histories = HashMap<String, List<Message>>()
        val due = LinkedHashMap<String, MutableList<SavedHelperReport>>()
        for (record in records.sortedBy { it.finishedAt }) {
            val stillDue = runCatching { stillDue(record, histories) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrDefault(false)
            if (stillDue) due.getOrPut(record.chatId) { mutableListOf() } += record
        }
        return due
    }

    private suspend fun stillDue(record: SavedHelperReport, histories: MutableMap<String, List<Message>>): Boolean {
        val delivered = conversations.get(record.chatId) == null ||
            record.messageId?.let { conversations.messageExists(it) } == true ||
            histories.getOrPut(record.chatId) { conversations.history(record.chatId) }.any { collected(it, record) }
        if (delivered) reports.drop(listOf(record.agentId))
        return !delivered
    }

    private fun collected(message: Message, record: SavedHelperReport): Boolean {
        if (message.createdAt < record.finishedAt) return false
        return when (message.role) {
            Role.TOOL -> message.toolResults.any { r ->
                holdsStart(r.content, record) || (r.callId == record.collectedBy && REPORT_TAG in r.content)
            }
            Role.USER -> message.parts.any { it is Part.Text && holdsStart(it.text, record) }
            else -> false
        }
    }

    /** Whether [text] holds [record]'s report: its tag and how it starts. */
    private fun holdsStart(text: String, record: SavedHelperReport): Boolean =
        holdsReport(text, record.agentId) && record.report.take(REPORT_START) in text

    private companion object {
        /** How much of a report's start must be there to count as it. */
        const val REPORT_START = 200
    }
}

/** How every helper report starts ([dev.locus.core.agent.tools.SubagentReport.wrap]). */
internal const val REPORT_TAG = "<subagent_report"

/** Whether [text] holds helper [agentId]'s report: its `<subagent_report agent="…" id="…">` tag. */
internal fun holdsReport(text: String, agentId: String): Boolean =
    Regex("<subagent_report agent=\"[^\"]*\" id=\"${Regex.escape(agentId)}\"").containsMatchIn(text)
