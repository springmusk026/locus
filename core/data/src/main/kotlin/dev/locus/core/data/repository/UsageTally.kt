package dev.locus.core.data.repository

import dev.locus.core.database.MessageUsageRow
import dev.locus.core.database.TranscriptVersion
import dev.locus.core.model.RequestCost
import dev.locus.core.model.Role
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.TokenUsage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow

/** One model request of a chat: what it used, the provider and model that answered (null when not recorded), and when it was sent. */
data class BilledRequest(val usage: TokenUsage, val providerId: String?, val model: String?, val sentAt: Long)

/**
 * What a helper's row counts of its chat: its assistant turns ([steps]), their tokens as a task budget counts them,
 * and each request with its usage, to price. Counted over the chat's messages in order, as a decoded transcript
 * would be (a helper's chat only grows, on one branch), without reading or decoding any message's content.
 */
data class UsageTally(val steps: Int = 0, val tokens: Long = 0, val requests: List<BilledRequest> = emptyList())

/**
 * A chat's [UsageTally], read incrementally like [TranscriptReader]: it watches the chat's one-row [TranscriptVersion]
 * and, when that changes, reads only the rows written since, and of those only their role and usage columns. A count
 * that doesn't add up (a deleted chat, rows out of order) counts the chat again from the start.
 */
internal class UsageTallyReader(
    private val version: (conversationId: String) -> Flow<TranscriptVersion>,
    private val rows: suspend (conversationId: String, after: Long, upTo: Long) -> List<MessageUsageRow>,
) {
    fun observe(conversationId: String): Flow<UsageTally> = flow {
        var tally = UsageTally()
        var count = 0
        var upTo = 0L
        version(conversationId).distinctUntilChanged().collect { v ->
            if (v.maxSeq < upTo || v.count < count) {
                tally = UsageTally()
                count = 0
                upTo = 0
            }
            var added = if (v.maxSeq > upTo) rows(conversationId, upTo, v.maxSeq) else emptyList()
            if (count + added.size != v.count || added.any { it.seq <= upTo }) {
                tally = UsageTally()
                count = 0
                added = rows(conversationId, 0, v.maxSeq)
            }
            tally = tally.plus(added)
            count += added.size
            upTo = v.maxSeq
            emit(tally)
        }
    }.distinctUntilChanged()

    companion object {
        /** [rows] added to this tally, as [ConversationRepository.toModel] reads each one's role and usage. */
        fun UsageTally.plus(rows: List<MessageUsageRow>): UsageTally {
            if (rows.isEmpty()) return this
            val billed = rows.mapNotNull { row -> decodeUsage(row.usageJson)?.let { BilledRequest(it, row.providerId, row.model, RequestCost.sentAt(row.createdAt, row.totalMs)) } }
            return UsageTally(
                steps = steps + rows.count { it.role == Role.ASSISTANT.name },
                tokens = tokens + billed.sumOf { TaskBudget.budgetTokens(it.usage) },
                requests = requests + billed,
            )
        }

        /** A row's usage, or null when it has none or it can't be read (as [TranscriptReader.decode]). */
        private fun decodeUsage(json: String?): TokenUsage? =
            json?.let { runCatching { ConversationRepository.json.decodeFromString(TokenUsage.serializer(), it) }.getOrNull() }
    }
}
