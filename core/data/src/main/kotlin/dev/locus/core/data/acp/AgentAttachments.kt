package dev.locus.core.data.acp

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.backup.isNoSpace
import dev.locus.core.data.repository.isImported
import dev.locus.core.remote.RemoteFs
import dev.locus.core.remote.SyncRules
import dev.locus.core.remote.SshService
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.valuesOrThrow
import dev.locus.core.model.FileTrees
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a coding agent takes in a prompt (its `promptCapabilities` from `initialize`): every agent takes text and
 * `resource_link`s; pictures, recordings and embedded text only when it says so.
 */
data class AttachCaps(val image: Boolean, val audio: Boolean, val embedded: Boolean) {
    companion object {
        fun of(agent: AcpAgentInfo?) = AttachCaps(agent?.promptImage == true, agent?.promptAudio == true, agent?.promptEmbedded == true)
    }
}

/** How one attached file goes to the agent (docs/design/unified-agent-chats.md, "Attachments"). */
sealed interface AttachPlan {
    /** An `image` block: the agent takes pictures. */
    data object Image : AttachPlan

    /** An `audio` block: the agent takes recordings. */
    data object Audio : AttachPlan

    /** Copied into the session's folder and sent as a `resource_link`: the agent reads it with its own tools. */
    data object Link : AttachPlan

    /** Its text in the prompt (a `resource` block): no folder to copy into, and the agent takes embedded text. */
    data object Embed : AttachPlan

    /** It can't go: [why]. */
    data class Refuse(val why: AttachRefusal) : AttachPlan
}

/** Why a file can't go to the agent; each has a message the chat shows. */
enum class AttachRefusal {
    /** A key, credential or environment file, or a file holding one of the vault's values. */
    SECRET,

    /** The saved keys can't be read now, so the file can't be checked for them. */
    KEYS_CLOSED,

    /** The phone hasn't room for the copies it needs on its way. */
    NO_SPACE,

    /** Nowhere to copy it (the computer's folder can't be written) and it isn't small text the agent can take inline. */
    NO_ROUTE,
}

/** The file as the planner sees it. */
data class AttachFile(val name: String, val mimeType: String, val size: Long, val text: Boolean)

object AttachPlanner {
    /**
     * How [file] goes to an agent with [caps]: a picture or recording of at most [AgentAttachments.MAX_INLINE] in its own
     * block when the agent takes those, else a copy in the session's folder ([canCopy]) linked by path, which every agent
     * takes; with no folder, small text inline when the agent takes embedded context; else refused. Only what goes as a
     * copy may be larger than that: the rest is held in memory whole.
     */
    fun plan(file: AttachFile, caps: AttachCaps, canCopy: Boolean): AttachPlan = when {
        SyncRules.isSecretName(file.name) -> AttachPlan.Refuse(AttachRefusal.SECRET)
        file.mimeType.startsWith("image/") && caps.image && file.size <= AgentAttachments.MAX_INLINE -> AttachPlan.Image
        file.mimeType.startsWith("audio/") && caps.audio && file.size <= AgentAttachments.MAX_INLINE -> AttachPlan.Audio
        canCopy -> AttachPlan.Link
        caps.embedded && file.text && file.size <= AgentAttachments.MAX_EMBED -> AttachPlan.Embed
        else -> AttachPlan.Refuse(AttachRefusal.NO_ROUTE)
    }

    /** [name], or `name (2).ext`, `name (3).ext`… the first that [taken] says is free. */
    fun freeName(name: String, taken: (String) -> Boolean): String {
        if (!taken(name)) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 }
        val stem = dot?.let { name.substring(0, it) } ?: name
        val ext = dot?.let { name.substring(it) }.orEmpty()
        return generateSequence(2) { it + 1 }.map { "$stem ($it)$ext" }.first { !taken(it) }
    }

    /** The dated folder copies go into, under the session's folder: `attachments/2026-12-16`. */
    fun folderFor(day: LocalDate): String = "$FOLDER/$day"

    const val FOLDER = "attachments"
}

/** A file sent, or one that couldn't be and why. */
sealed interface AttachResult {
    data class Sent(val block: AcpPromptBlock, val shown: ExternalAttachment) : AttachResult

    data class Failed(val name: String, val why: AttachRefusal) : AttachResult
}

/**
 * Sends the files a user attached to a coding agent's message (docs/design/unified-agent-chats.md, "Attachments"):
 * each is checked for credentials, then goes as [AttachPlanner] says. Copies land in the session's folder, in the
 * phone's workspace or, over SSH, on the computer by SFTP; a file already in that folder is linked where it is
 * ([inPlace]). There is no largest size: what doesn't go inside the message only needs room for its copies.
 */
@Singleton
class AgentAttachments(
    private val workspace: Workspace,
    /** Runs [block] on SSH host [hostId]'s files (SFTP). */
    remote: suspend (hostId: String, block: suspend (RemoteFs) -> String) -> String,
    /** The vault's values, kept out of anything sent. Throws when they can't be read: then no file goes. */
    private val vaultValues: suspend () -> Collection<String>,
    /** Where a file's copy is kept while it's checked and sent: in Locus's cache, out of Linux's reach. */
    snapshots: File,
    freeBytes: (File) -> Long = File::getUsableSpace,
) {
    /** Locus's copies, read without following a link Linux put at the name or swapped in on the way (#597). */
    private val files = dev.locus.core.data.repository.AttachmentFiles(workspace)

    private val snapshots = AttachSnapshots(snapshots, files, freeBytes)
    private val folder = SessionFolder(workspace, remote)

    @Inject constructor(workspace: Workspace, ssh: SshService, vault: SecretStore, @ApplicationContext context: Context) : this(
        workspace,
        remote = { host, block -> ssh.withSftp(host) { block(it) } },
        vaultValues = { vault.valuesOrThrow() },
        snapshots = File(context.cacheDir, SNAPSHOTS),
    )

    /**
     * Whether [file] (Locus's copy, just attached, or one [inPlace]) may go at all: not a credential's name, and none of
     * the vault's values in it as written. [blocks] checks the name again, and scans the bytes it sends once more,
     * since the file may have changed in between. The scan catches a value pasted as is, not one shortened, encoded or
     * compressed: a guard, not a guarantee. A file that can't be read without following a link can't go at all, nor can
     * any while the saved keys can't be read.
     */
    suspend fun check(file: File, name: String): AttachRefusal? = withContext(Dispatchers.IO) {
        secretName(name) ?: scanned(file, vault())
    }

    /** Whether [file] holds one of [values] (null: they can't be read), or can't be looked into. */
    private suspend fun scanned(file: File, values: Collection<String>?): AttachRefusal? = when {
        values == null -> AttachRefusal.KEYS_CLOSED
        values.isEmpty() -> null
        else -> currentCoroutineContext().let { context -> runCatchingCancellable { files.read(file) { SyncRules.containsSecret(StoppableInput(it, context), values) } } }
            .fold({ holds -> AttachRefusal.SECRET.takeIf { holds } }, { AttachRefusal.NO_ROUTE })
    }

    /**
     * Whether [file] already is in the folder of a session running at [where], on the phone: it goes as it is, as an `@`
     * file does, with no copy of it anywhere. Never one of Locus's own copies, which are cleared up once sent.
     */
    fun inPlace(where: ExternalWhere?, file: File): Boolean = where is ExternalWhere.Phone && !isImported(file) && runCatching {
        val folder = workspace.resolveStored(where.folder.ifEmpty { "." })
        file.isFile && file.canonicalPath.startsWith(folder.path + File.separator)
    }.getOrDefault(false)

    /**
     * The bytes a new file of [size] takes on the phone until it's sent from a session at [where], with [waiting] (sizes) to go
     * before it: Locus's copy, one snapshot at a time, and on the phone each one's copy in the session's folder, as [send] makes them.
     */
    fun needs(where: ExternalWhere?, waiting: List<Long>, size: Long): Long =
        size + maxOf(size, waiting.maxOrNull() ?: 0) + if (where is ExternalWhere.Ssh) 0 else size + waiting.sum()

    /**
     * [files] (Locus's copies, with name and type) as blocks for an agent with [caps] running at [where], one after
     * another; [onFile] is told each one's name as its turn comes. They stay where they are, so a send that is stopped can
     * be made again: [sent] clears up once the message went.
     */
    suspend fun blocks(where: ExternalWhere, caps: AttachCaps, files: List<Pending>, day: LocalDate = LocalDate.now(), onFile: (String) -> Unit = {}): List<AttachResult> =
        withContext(Dispatchers.IO) {
            val values = vault()
            files.map { p ->
                onFile(p.name)
                runCatchingCancellable { send(where, caps, p, day, values) }
                    .getOrElse { AttachResult.Failed(p.name, if (it.isNoSpace()) AttachRefusal.NO_SPACE else AttachRefusal.NO_ROUTE) }
            }
        }

    /**
     * The message with [files] went as [results]: Locus's inbox copy of each goes where the chat now shows the one in the
     * session's folder. Only such a copy: a file attached [inPlace] is the user's own.
     */
    suspend fun sent(files: List<Pending>, results: List<AttachResult>) = withContext(Dispatchers.IO) {
        files.zip(results).forEach { (p, result) ->
            if (result is AttachResult.Sent && result.shown.path != p.path && isImported(File(p.path))) runCatching { FileTrees.delete(File(p.path)) }
        }
    }

    /** One attached file waiting to go: Locus's copy at [path], or the user's own file [inPlace]. */
    data class Pending(val name: String, val path: String, val mimeType: String, val size: Long)

    /**
     * [p] checked again and read once, without following a link (#597), into a snapshot ([AttachSnapshots]). It's scanned
     * for the vault's [values] (null: they can't be read, so nothing goes), and the type is probed, the text embedded and
     * the copy made from the same snapshot, so what is sent is what was checked.
     */
    private suspend fun send(where: ExternalWhere, caps: AttachCaps, p: Pending, day: LocalDate, values: Collection<String>?): AttachResult {
        val source = File(p.path)
        val refused = secretName(p.name) ?: AttachRefusal.KEYS_CLOSED.takeIf { values == null }
        val linked = AttachPlanner.plan(AttachFile(p.name, p.mimeType, source.length(), text = false), caps, canCopy = true) == AttachPlan.Link
        return when {
            refused != null -> AttachResult.Failed(p.name, refused)
            linked && inPlace(where, source) -> asItIs(p, source, values)
            // On the phone a copy in the session's folder needs room beside the snapshot; what goes inside the message doesn't.
            else -> snapshots.take(source, copies = if (linked && where is ExternalWhere.Phone) 2 else 1) { shot ->
                if (shot.holds(values.orEmpty())) AttachResult.Failed(p.name, AttachRefusal.SECRET) else route(where, caps, p, shot, day)
            }
        }
    }

    /** [p], the user's own [file] in the session's folder, as a link to it: scanned where it is, as the agent reads it there. */
    private suspend fun asItIs(p: Pending, file: File, values: Collection<String>?): AttachResult =
        scanned(file, values)?.let { AttachResult.Failed(p.name, it) }
            ?: link(p, "${ProjectFiles.GUEST_ROOT}/${workspace.stored(file)}", file.path, file.length())

    /** [p], allowed to go: as its own block, a copy in the session's folder, inline text, or not at all. */
    private suspend fun route(where: ExternalWhere, caps: AttachCaps, p: Pending, shot: AttachSnapshot, day: LocalDate): AttachResult {
        val file = AttachFile(p.name, p.mimeType, shot.size, text = p.mimeType.startsWith("text/") || shot.looksLikeText())
        val plan = AttachPlanner.plan(file, caps, canCopy = true)
        val linked = if (plan == AttachPlan.Link) linked(where, p, shot, day) else null
        // The folder couldn't be written (the computer refused the upload): inline, or not at all.
        return linked ?: inMessage(p, shot, if (plan == AttachPlan.Link) AttachPlanner.plan(file, caps, canCopy = false) else plan)
    }

    /**
     * [p] as a copy in the session's folder, linked; null when it can't be written there. The bubble's chip opens the copy
     * the phone has: the one in the session's folder on the phone, Locus's own over SSH.
     */
    private suspend fun linked(where: ExternalWhere, p: Pending, shot: AttachSnapshot, day: LocalDate): AttachResult? {
        val copied = runCatchingCancellable { folder.copy(where, shot, p.name, day) }
        // A full phone is said as that; a full disk on the computer is the computer refusing.
        copied.exceptionOrNull()?.let { if (where is ExternalWhere.Phone && it.isNoSpace()) throw it }
        val (agentPath, phoneCopy) = copied.getOrNull() ?: return null
        return link(p, agentPath, phoneCopy?.path ?: p.path, shot.size)
    }

    /** The vault's values; null when they can't be read, which is not the same as none. */
    private suspend fun vault(): Collection<String>? = runCatchingCancellable { vaultValues() }.getOrNull()

    companion object {
        /** The largest picture or recording inside the message itself, as the largest a chat keeps from an agent. */
        const val MAX_INLINE = WorkspaceMediaSink.MAX_BYTES

        /** The largest text that goes inline (a `resource`), as an `@` file's. */
        const val MAX_EMBED = ExternalAgents.MAX_EMBED

        /** A name that stays one file name: no folders, nothing hidden. */
        fun safeName(name: String): String =
            name.substringAfterLast('/').substringAfterLast('\\').trim().trimStart('.').ifEmpty { "file" }

        /** [AttachSnapshots]' folder in the cache. */
        private const val SNAPSHOTS = "agent-files"
    }
}

/** A credential's name: refused when attached, and again as the file goes. */
private fun secretName(name: String): AttachRefusal? = AttachRefusal.SECRET.takeIf { SyncRules.isSecretName(name) }

/** [p] as a link to [agentPath], the path the agent reads it at; the bubble's chip opens [path] on the phone. */
private fun link(p: AgentAttachments.Pending, agentPath: String, path: String, size: Long) =
    AttachResult.Sent(AcpPromptBlock.Link("file://$agentPath", agentPath.substringAfterLast('/'), p.mimeType, size), shown(p, path, size))

private fun shown(p: AgentAttachments.Pending, path: String, size: Long) =
    ExternalAttachment(p.name, path, p.mimeType, image = p.mimeType.startsWith("image/"), size = size)

/** [p] in the message itself, as [plan] says; read into memory only here, where the plan keeps its size small. */
private fun inMessage(p: AgentAttachments.Pending, shot: AttachSnapshot, plan: AttachPlan): AttachResult {
    val block = when (plan) {
        AttachPlan.Image -> AcpPromptBlock.Image(base64(shot.bytes()), p.mimeType)
        AttachPlan.Audio -> AcpPromptBlock.Audio(base64(shot.bytes()), p.mimeType)
        AttachPlan.Embed -> AcpPromptBlock.Resource("file:///${p.name}", shot.bytes().decodeToString(), p.mimeType)
        AttachPlan.Link, is AttachPlan.Refuse -> null
    }
    return if (block != null) AttachResult.Sent(block, shown(p, p.path, shot.size)) else AttachResult.Failed(p.name, (plan as? AttachPlan.Refuse)?.why ?: AttachRefusal.NO_ROUTE)
}

private fun base64(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)
