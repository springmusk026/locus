package dev.locus.core.data.acp

import dev.locus.core.database.ExternalAgentChatDao
import dev.locus.core.database.ExternalAgentChatEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Agent chats' transcripts as [ExternalAgents] stores and reads them (docs/design/external-agents.md, "Transcript size"):
 * capped by [ExternalTranscriptCap] on every save, their full texts in [fullTexts]; one stored over the cap before
 * there was one is capped when it opens.
 */
internal class ExternalTranscriptRows(private val dao: ExternalAgentChatDao, private val fullTexts: ExternalFullTexts, private val scope: CoroutineScope) {
    private val swept = AtomicBoolean(false)

    /**
     * [row]'s transcript as the chat starts with it. A long one (megabytes of JSON) is decoded off the main thread, a
     * short one isn't worth the hop; one over the cap is capped and stored so, keeping its place in the lists.
     */
    suspend fun initial(chatId: String, row: ExternalAgentChatEntity): ExternalTranscript {
        val decode = { AcpTimings.time(chatId, "decode", { t -> "chars=${row.transcript.length} items=${t.items.size}" }) { ExternalTranscript.decode(row.transcript) } }
        if (row.transcript.length <= DECODE_INLINE_CHARS) return decode()
        val (decoded, over) = withContext(Dispatchers.Default) { decode() to (ExternalTranscriptCap.utf8Bytes(row.transcript) > ExternalTranscriptCap.BUDGET_BYTES) }
        // One that couldn't be read decodes empty: storing that would lose it.
        return if (over && decoded.items.isNotEmpty()) store(chatId, decoded, row.updatedAt) else decoded
    }

    /** Stores [transcript] for [chatId] within the cap, its full texts written first; returns what was stored. */
    suspend fun store(chatId: String, transcript: ExternalTranscript, at: Long): ExternalTranscript {
        val batch = fullTexts.batch(chatId)
        val fitted = ExternalTranscriptCap.fit(transcript, batch)
        batch.write()
        dao.setTranscript(chatId, fitted.json, at)
        return fitted.transcript
    }

    suspend fun fullText(chatId: String, shortened: ExternalShortened): File? = shortened.file?.let { fullTexts.file(chatId, it) }

    suspend fun forget(chatId: String) = fullTexts.delete(chatId)

    /** Full texts of chats that are gone (a restored backup, a delete cut short), cleared once a run. */
    fun sweepOnce() {
        if (!swept.compareAndSet(false, true)) return
        scope.launch { runCatching { fullTexts.sweep { id -> dao.transcriptBytes(id) != null } } }
    }

    private companion object {
        /** Transcripts up to this size are decoded where [initial] runs (well under a millisecond); longer ones off the main thread. */
        const val DECODE_INLINE_CHARS = 16_384
    }
}
