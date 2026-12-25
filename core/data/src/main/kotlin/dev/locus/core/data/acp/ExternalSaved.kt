package dev.locus.core.data.acp

/** What is kept on the phone for each coding agent's chat outside the database: queued messages, a kept run, full texts, copies of Linux files. */
class ExternalSaved internal constructor(
    private val queues: ExternalQueueStore,
    private val keptRuns: KeptStore,
    private val transcripts: ExternalTranscriptRows,
    private val agentFiles: AgentFileResolver,
) {
    /** Deletes it for chats [ids], whose rows are gone. */
    suspend fun forget(ids: Collection<String>) = ids.forEach { id ->
        queues.save(id, emptyList())
        keptRuns.save(id, 0, null)
        transcripts.forget(id) { agentFiles.forget(id) }
    }
}
