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
     * Chat [chatId]'s row, or null when it's gone or couldn't be read whole ([ExternalAgentChatDao.load] fails rather
     * than give cut-off JSON). Callers treat both alike: nothing opens, nothing is stored over it.
     */
    suspend fun row(chatId: String): ExternalAgentChatEntity? = try {
        dao.load(chatId)
    } catch (e: IllegalStateException) {
        android.util.Log.w(TAG, "Couldn't read chat $chatId's transcript", e)
        null
    }

    /** [json] decoded, off the main thread when long; null when it can't be read. */
    suspend fun read(chatId: String, json: String): ExternalTranscript? {
        val decode = { AcpTimings.time(chatId, "decode", { t -> "chars=${json.length} items=${t?.items?.size}" }) { ExternalTranscript.read(json) } }
        return if (json.length <= DECODE_INLINE_CHARS) decode() else withContext(Dispatchers.Default) { decode() }
    }

    /**
     * [row]'s transcript as the chat starts with it; one over the cap is capped and stored so, keeping its place in the
     * lists. Null when it can't be read (a newer version's, a damaged one): the chat doesn't open, so no save replaces it.
     */
    suspend fun initial(chatId: String, row: ExternalAgentChatEntity): ExternalTranscript? {
        val decoded = read(chatId, row.transcript) ?: return null
        // Only a long one can be over: a short one isn't measured.
        val over = row.transcript.length > DECODE_INLINE_CHARS &&
            withContext(Dispatchers.Default) { ExternalTranscriptCap.utf8Bytes(row.transcript) > ExternalTranscriptCap.BUDGET_BYTES }
        return if (over) store(chatId, decoded, row.updatedAt, keepWhole = true) else decoded
    }

    /**
     * Stores [transcript] for [chatId] within the cap, its full texts written first; returns what was stored. A chat
     * deleted meanwhile gets nothing: no folder of full texts made again after its delete removed it. With [keepWhole]
     * (capping a row stored before the cap, as it opens), a full text that couldn't be written (a full disk) leaves the
     * row as it was rather than lose that text for good, and [transcript] comes back whole. A normal save stores the
     * capped row anyway, so the chat's new turns are kept; the text it couldn't write shows as not kept.
     */
    suspend fun store(chatId: String, transcript: ExternalTranscript, at: Long, keepWhole: Boolean = false): ExternalTranscript {
        if (dao.transcriptBytes(chatId) == null) return transcript
        val batch = fullTexts.batch(chatId)
        val fitted = ExternalTranscriptCap.fit(transcript, batch)
        val writes = batch.writes
        // Every full text written, or a normal save, which stores the capped row either way.
        val stores = batch.write() || !keepWhole
        // Deleted while the files were written (a turn's last save, the chat deleted under it): its row went before
        // its full texts did, so they go now rather than wait for the next sweep.
        val gone = writes && dao.transcriptBytes(chatId) == null
        if (gone) fullTexts.delete(chatId) else if (stores) dao.setTranscript(chatId, fitted.json, at)
        return if (!gone && stores) fitted.transcript else transcript
    }

    /** [transcript] of [chatId] as [store] would store it, its full texts written, for a write that goes with others. */
    suspend fun fitted(chatId: String, transcript: ExternalTranscript): String {
        val batch = fullTexts.batch(chatId)
        val fitted = ExternalTranscriptCap.fit(transcript, batch)
        batch.write()
        return fitted.json
    }

    suspend fun fullText(chatId: String, shortened: ExternalShortened): File? = shortened.file?.let { fullTexts.file(chatId, it) }

    /** Deletes chat [chatId]'s full texts, then runs [alsoForget] off the main thread (its copies of Linux files, [AgentFileResolver.forget]). False when either left something. */
    suspend fun forget(chatId: String, alsoForget: () -> Boolean = { true }): Boolean {
        val texts = fullTexts.delete(chatId)
        return withContext(Dispatchers.IO) { alsoForget() } && texts
    }

    /**
     * Full texts of chats that are gone (a restored backup, a delete cut short), cleared once a run, and then [alsoSweep]
     * (the chats' copies of Linux files, [AgentFileResolver.sweep]).
     */
    fun sweepOnce(alsoSweep: suspend () -> Unit = {}) {
        if (!swept.compareAndSet(false, true)) return
        scope.launch {
            runCatching { fullTexts.sweep { id -> dao.transcriptBytes(id) != null } }
            runCatching { alsoSweep() }
        }
    }

    private companion object {
        /** Transcripts up to this size are decoded where [initial] runs (well under a millisecond); longer ones off the main thread. */
        const val DECODE_INLINE_CHARS = 16_384
        const val TAG = "LocusAcp"
    }
}
