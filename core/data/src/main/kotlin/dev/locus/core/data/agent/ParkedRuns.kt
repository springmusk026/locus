package dev.locus.core.data.agent

import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.ApprovalScope
import dev.locus.core.agent.CallMachine
import dev.locus.core.agent.CallPlace
import dev.locus.core.agent.ParkedApprovals
import dev.locus.core.agent.ParkedStep
import dev.locus.core.agent.RememberOffer
import dev.locus.core.agent.rowsOfArguments
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.Part
import dev.locus.core.model.ToolRisk
import dev.locus.core.data.needsyou.Proposal
import dev.locus.core.data.repository.deleteSaved
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.time.Duration.Companion.days

/**
 * A chat's parked approval as the chat shows it (docs/design/approvals-waiting.md, "Parked approvals"): the card's
 * [request], when it parked and when it expires. [expired]: nobody answered in time; the call didn't run and the
 * card stays, unanswerable, until the user dismisses it or the chat moves on.
 */
data class ParkedApproval(val request: ApprovalRequest, val since: Long, val expiresAt: Long, val expired: Boolean = false) {
    val callId: String get() = request.callId
}

/** A [ParkedStep] as saved: the card's words and choices, and what the step had done, as plain data. */
@Serializable
internal data class ParkedRecord(
    val chatId: String,
    val assistantId: String,
    val callId: String,
    val toolName: String,
    val risk: ToolRisk,
    val summary: String,
    val argumentsJson: String,
    val reviewerNote: String? = null,
    /** [ApprovalFlag] names; null when the request's were unknown (it then asks again on resume). */
    val flags: List<String>? = null,
    val remember: SavedOffer? = null,
    val rememberNote: String? = null,
    val siteForTask: String? = null,
    /** [ApprovalRequest.why] and the card's field rows, so a parked card shows the reason and the message as the live one did. */
    val why: String? = null,
    val previewJson: String? = null,
    /** [ApprovalRequest.lineSaysAll]; false in a record from before it was kept. */
    val lineSaysAll: Boolean = false,
    /** [ApprovalRequest.place]; null in a record from before it was kept. */
    val place: SavedPlace? = null,
    val done: List<Part.ToolResult> = emptyList(),
    val repaired: List<String> = emptyList(),
    val since: Long,
    val expiresAt: Long,
    val expired: Boolean = false,
) {
    @Serializable
    data class SavedOffer(val tool: String, val kind: ApprovalScopeKind, val value: String, val label: String, val always: Boolean)

    /** [remote] is null for this phone, and where the machine wasn't [known]. */
    @Serializable
    data class SavedPlace(val project: String?, val known: Boolean, val remote: SavedMachine? = null) {
        fun place() = CallPlace(project, remote?.let { CallMachine.Remote(it.id, it.name, it.folder) } ?: CallMachine.Phone.takeIf { known })

        companion object {
            fun of(place: CallPlace) = SavedPlace(place.project, place.machine != null, (place.machine as? CallMachine.Remote)?.let { SavedMachine(it.id, it.name, it.folder) })
        }
    }

    @Serializable
    data class SavedMachine(val id: String, val name: String, val folder: String)

    /**
     * The card as it was. Flags Locus no longer knows make it unknown (asked again on resume, never answered with less).
     * The card's per-language words and a file's change aren't kept: it shows its English summary and field rows, the change's
     * arguments among them.
     */
    fun request(): ApprovalRequest {
        val known = flags?.map { name -> ApprovalFlag.entries.firstOrNull { it.name == name } }
        return ApprovalRequest(
            chatId, callId, toolName, risk, summary, argumentsJson,
            reviewerNote = reviewerNote,
            remember = remember?.let { RememberOffer(ApprovalScope(it.tool, it.kind, it.value, it.label), it.always) },
            rememberNote = rememberNote,
            flags = known?.takeIf { it.none { f -> f == null } }?.filterNotNull()?.toSet(),
            siteForTask = siteForTask,
            // One without rows is from before they were kept, unless its line says it all.
            preview = Proposal.previewOf(previewJson) ?: if (lineSaysAll) null else rowsOfArguments(summary.lineSequence().first(), argumentsJson),
            why = why,
            lineSaysAll = lineSaysAll,
            place = place?.place(),
        )
    }

    fun step(): ParkedStep = ParkedStep(assistantId, request(), done, repaired.toSet())

    fun shown(): ParkedApproval = ParkedApproval(request(), since, expiresAt, expired)

    companion object {
        fun of(step: ParkedStep, since: Long, expiresAt: Long): ParkedRecord {
            val r = step.request
            return ParkedRecord(
                r.conversationId, step.assistantId, r.callId, r.toolName, r.risk, r.summary, r.argumentsJson,
                reviewerNote = r.reviewerNote,
                flags = r.flags?.map { it.name }?.sorted(),
                remember = r.remember?.let { SavedOffer(it.scope.tool, it.scope.kind, it.scope.value, it.scope.label, it.always) },
                rememberNote = r.rememberNote,
                siteForTask = r.siteForTask,
                why = r.why,
                previewJson = r.preview?.let { Proposal.previewJson(it, r.summary, r.argumentsJson) },
                lineSaysAll = r.lineSaysAll,
                place = r.place?.let(SavedPlace::of),
                done = step.done,
                repaired = step.repaired.sorted(),
                since = since,
                expiresAt = expiresAt,
            )
        }
    }
}

/**
 * Parked approvals, one small JSON file per chat in no-backup storage, so a parked run survives the app being killed
 * and the phone restarting, with no database change (as [MessageQueue] keeps queued messages). A restored backup
 * never brings one back: the call it would run belongs to a phone state that's gone.
 *
 * A record is removed before its call runs ([take]), never after: a process that dies while the call runs can't run
 * it again from here (startup recovery answers it from the audit log, as for any call cut off mid-run).
 */
internal class ParkedRuns(
    private val dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Told (title, details) when a record can't be saved or read; the app passes the Diagnostics log. */
    private val report: (title: String, details: String) -> Unit = { _, _ -> },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    /** Saves [step] for its chat, replacing any earlier one; returns what the chat shows. */
    fun park(step: ParkedStep): ParkedApproval = synchronized(lock) {
        val now = clock()
        val record = ParkedRecord.of(step, now, now + EXPIRY.inWholeMilliseconds)
        write(record)
        record.shown()
    }

    /** Every chat's saved record, for startup; unreadable files are set aside (never deleted) and reported. */
    fun load(): List<ParkedRecord> = synchronized(lock) {
        dir.listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) }.orEmpty().mapNotNull { file ->
            val text = try {
                readSavedFile(file) ?: return@mapNotNull null
            } catch (e: IOException) {
                report("A parked approval couldn't be read", "${file.name} left in place: ${e.javaClass.simpleName}: ${e.message}")
                return@mapNotNull null
            }
            runCatching { json.decodeFromString(ParkedRecord.serializer(), text) }
                .onFailure { setAside(file, it) }
                .getOrNull()
                ?.takeIf { it.chatId == file.name.removeSuffix(SUFFIX) }
        }
    }

    fun get(chatId: String): ParkedRecord? = synchronized(lock) {
        val file = fileOf(chatId) ?: return null
        if (!file.isFile) return null
        runCatching { json.decodeFromString(ParkedRecord.serializer(), file.readText()) }.getOrNull()
    }

    /** Keeps [chatId]'s record as expired: the chat shows it until it's dismissed. */
    fun expire(chatId: String): ParkedRecord? = synchronized(lock) {
        val record = get(chatId) ?: return null
        val expired = record.copy(expired = true)
        write(expired)
        expired
    }

    /** Removes [chatId]'s record; false only when one is still there (it couldn't be deleted). */
    fun remove(chatId: String): Boolean = synchronized(lock) {
        val file = fileOf(chatId) ?: return true
        file.delete() || !file.exists()
    }

    /** [remove] for deleted chats [chatIds], with a copy set aside as unreadable. */
    fun forget(chatIds: Collection<String>): Boolean = synchronized(lock) {
        chatIds.filter(SAFE_ID::matches).map { dir.deleteSaved(it, SUFFIX) }.all { it }
    }

    private fun fileOf(chatId: String): File? = if (SAFE_ID.matches(chatId)) File(dir, chatId + SUFFIX) else null

    /** Atomically: a temp file, synced, renamed over the old one. */
    private fun write(record: ParkedRecord) {
        val file = fileOf(record.chatId) ?: return
        try {
            dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                out.write(json.encodeToString(ParkedRecord.serializer(), record).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) throw IOException("Couldn't rename ${tmp.name} to ${file.name}")
        } catch (e: IOException) {
            report("A parked approval couldn't be saved", "Chat ${record.chatId}: ${e.javaClass.simpleName}: ${e.message}. It waits in memory only.")
        }
    }

    private fun setAside(file: File, cause: Throwable) {
        val kept = File(file.parentFile, file.name + ".corrupt")
        val moved = runCatching { file.renameTo(kept) }.getOrDefault(false)
        report("A parked approval couldn't be read", "${file.name} ${if (moved) "kept as ${kept.name}" else "left in place"}: ${cause.javaClass.simpleName}: ${cause.message}")
    }

    companion object {
        /** How long a parked approval waits for an answer before it expires. */
        val EXPIRY = ParkedApprovals.EXPIRY_DAYS.days

        private const val SUFFIX = ".json"
        private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,100}")
    }
}
