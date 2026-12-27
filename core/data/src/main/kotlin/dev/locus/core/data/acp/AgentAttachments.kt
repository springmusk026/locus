package dev.locus.core.data.acp

import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.remote.RemoteFs
import dev.locus.core.data.remote.SyncRules
import dev.locus.core.data.ssh.SshService
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.valuesOrThrow
import dev.locus.core.model.FileTrees
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
    /** Larger than [AgentAttachments.MAX_BYTES]. */
    TOO_BIG,

    /** A key, credential or environment file, or a file holding one of the vault's values. */
    SECRET,

    /** The saved keys can't be read now, so the file can't be checked for them. */
    KEYS_CLOSED,

    /** Nowhere to copy it (the computer's folder can't be written) and it isn't small text the agent can take inline. */
    NO_ROUTE,
}

/** The file as the planner sees it. */
data class AttachFile(val name: String, val mimeType: String, val size: Long, val text: Boolean)

object AttachPlanner {
    /**
     * How [file] goes to an agent with [caps]: a picture or recording in its own block when the agent takes those,
     * else a copy in the session's folder ([canCopy]) linked by path, which every agent takes; with no folder,
     * small text inline when the agent takes embedded context; else refused.
     */
    fun plan(file: AttachFile, caps: AttachCaps, canCopy: Boolean): AttachPlan = when {
        file.size > AgentAttachments.MAX_BYTES -> AttachPlan.Refuse(AttachRefusal.TOO_BIG)
        SyncRules.isSecretName(file.name) -> AttachPlan.Refuse(AttachRefusal.SECRET)
        file.mimeType.startsWith("image/") && caps.image -> AttachPlan.Image
        file.mimeType.startsWith("audio/") && caps.audio -> AttachPlan.Audio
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
 * each is checked (size, credentials), then goes as [AttachPlanner] says. Copies land in the session's folder, in
 * the phone's workspace or, over SSH, on the computer by SFTP.
 */
@Singleton
class AgentAttachments(
    private val workspace: Workspace,
    /** Runs [block] on SSH host [hostId]'s files (SFTP). */
    private val remote: suspend (hostId: String, block: suspend (RemoteFs) -> String) -> String,
    /** The vault's values, kept out of anything sent. Throws when they can't be read: then no file goes. */
    private val vaultValues: suspend () -> Collection<String>,
) {
    /** Locus's copies, read without following a link Linux put at the name or swapped in on the way (#597). */
    private val files = dev.locus.core.data.repository.AttachmentFiles(workspace)

    @Inject constructor(workspace: Workspace, ssh: SshService, vault: SecretStore) : this(
        workspace,
        remote = { host, block -> ssh.withSftp(host) { block(it) } },
        vaultValues = { vault.valuesOrThrow() },
    )

    /**
     * Whether [file] (Locus's copy, just attached) may go at all: not too big, not a credential's name, and none of the
     * vault's values in it as written. [blocks] checks size and name again, and scans the bytes it sends once more,
     * since the file may have changed in between. The scan catches a value pasted as is, not one shortened, encoded or
     * compressed: a guard, not a guarantee. A file that can't be read without following a link can't go at all, nor can
     * any while the saved keys can't be read.
     */
    suspend fun check(file: File, name: String): AttachRefusal? = withContext(Dispatchers.IO) {
        named(file, name) ?: scanned(file, vault())
    }

    /** Whether [file] holds one of [values] (null: they can't be read), or can't be looked into. */
    private suspend fun scanned(file: File, values: Collection<String>?): AttachRefusal? = when {
        values == null -> AttachRefusal.KEYS_CLOSED
        values.isEmpty() -> null
        else -> runCatchingCancellable { files.read(file) { SyncRules.containsSecret(it, values) } }
            .fold({ holds -> AttachRefusal.SECRET.takeIf { holds } }, { AttachRefusal.NO_ROUTE })
    }

    /** Too big, or a credential's name: what's checked again as a file goes. */
    private fun named(file: File, name: String): AttachRefusal? = when {
        file.length() > MAX_BYTES -> AttachRefusal.TOO_BIG
        SyncRules.isSecretName(name) -> AttachRefusal.SECRET
        else -> null
    }

    /** [files] (Locus's copies, with name and type) as blocks for an agent with [caps] running at [where]. */
    suspend fun blocks(where: ExternalWhere, caps: AttachCaps, files: List<Pending>, day: LocalDate = LocalDate.now()): List<AttachResult> =
        withContext(Dispatchers.IO) {
            val values = vault()
            files.map { p ->
                try {
                    send(where, caps, p, day, values)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    AttachResult.Failed(p.name, AttachRefusal.NO_ROUTE)
                }
            }
        }

    /** One attached file waiting to go: Locus's copy at [path]. */
    data class Pending(val name: String, val path: String, val mimeType: String, val size: Long)

    /**
     * [p] checked again and read once, without following a link (#597): the bytes are scanned for the vault's [values],
     * (null: they can't be read, so nothing goes), and the type is probed, the text embedded and the copy made from the same bytes, so what is sent is what was checked.
     */
    private suspend fun send(where: ExternalWhere, caps: AttachCaps, p: Pending, day: LocalDate, values: Collection<String>?): AttachResult {
        val source = File(p.path)
        val refused = named(source, p.name) ?: AttachRefusal.KEYS_CLOSED.takeIf { values == null }
        val bytes = if (refused == null) files.readBytes(source, MAX_BYTES) else null
        return when {
            refused != null -> AttachResult.Failed(p.name, refused)
            // Grew past the cap since it was measured.
            bytes == null -> AttachResult.Failed(p.name, AttachRefusal.TOO_BIG)
            !values.isNullOrEmpty() && SyncRules.containsSecret(bytes, values) -> AttachResult.Failed(p.name, AttachRefusal.SECRET)
            else -> route(where, caps, p, Read(source, bytes), day)
        }
    }

    /** Locus's copy at [file], and what was read of it. */
    private class Read(val file: File, val bytes: ByteArray)

    /** [p], allowed to go: as its own block, a copy in the session's folder, inline text, or not at all. */
    private suspend fun route(where: ExternalWhere, caps: AttachCaps, p: Pending, source: Read, day: LocalDate): AttachResult {
        val bytes = source.bytes
        val file = AttachFile(p.name, p.mimeType, bytes.size.toLong(), text = p.mimeType.startsWith("text/") || looksLikeText(bytes))
        val shown = { path: String -> ExternalAttachment(p.name, path, p.mimeType, image = p.mimeType.startsWith("image/"), size = file.size) }
        var plan = AttachPlanner.plan(file, caps, canCopy = true)
        if (plan == AttachPlan.Link) {
            val linked = runCatching { copy(where, source, p, day) }.getOrNull()
            if (linked != null) {
                val (agentPath, phoneCopy) = linked
                // The bubble's chip opens the copy the phone has: the one in the session's folder on the phone (Locus's
                // inbox copy then goes, it's served its turn), Locus's own over SSH.
                val chip = phoneCopy?.path ?: p.path
                if (phoneCopy != null) runCatching { FileTrees.delete(source.file) }
                return AttachResult.Sent(AcpPromptBlock.Link("file://$agentPath", agentPath.substringAfterLast('/'), p.mimeType, file.size), shown(chip))
            }
            // The folder couldn't be written (the computer refused the upload): inline, or not at all.
            plan = AttachPlanner.plan(file, caps, canCopy = false)
        }
        return when (plan) {
            AttachPlan.Image -> AttachResult.Sent(AcpPromptBlock.Image(base64(bytes), p.mimeType), shown(p.path))
            AttachPlan.Audio -> AttachResult.Sent(AcpPromptBlock.Audio(base64(bytes), p.mimeType), shown(p.path))
            AttachPlan.Embed -> AttachResult.Sent(AcpPromptBlock.Resource("file:///${p.name}", bytes.decodeToString(), p.mimeType), shown(p.path))
            is AttachPlan.Refuse -> AttachResult.Failed(p.name, plan.why)
            AttachPlan.Link -> AttachResult.Failed(p.name, AttachRefusal.NO_ROUTE)
        }
    }

    /**
     * Copies what was read of [source] into the session's dated attachments folder; returns the path the agent sees and, on the phone,
     * the copy. On the phone it's written as every write into the workspace is ([Workspace.write]): no folder on the
     * way may be a link, and the file is opened without following one, so a link Linux left at the name or a folder
     * swapped for one is refused rather than written through; a name taken by anything, a dangling link too, is skipped.
     */
    private suspend fun copy(where: ExternalWhere, source: Read, p: Pending, day: LocalDate): Pair<String, File?> = when (where) {
        is ExternalWhere.Phone -> {
            val rel = listOf(where.folder, AttachPlanner.folderFor(day)).filter { it.isNotEmpty() }.joinToString("/")
            require(rel.split('/').none { it == ".." }) { "$rel climbs out of the workspace" }
            // Not canonicalised: a folder on the way that is a link must be seen as one by the write, not resolved away.
            val dir = File(workspace.base, rel)
            val target = File(dir, AttachPlanner.freeName(safeName(p.name)) { FileTrees.exists(File(dir, it)) })
            workspace.write(target) { out -> out.write(source.bytes) }
            "${ProjectFiles.GUEST_ROOT}/${workspace.stored(target)}" to target
        }
        is ExternalWhere.Ssh -> remote(where.hostId) { fs ->
            val dir = "${where.cwd.trimEnd('/')}/${AttachPlanner.folderFor(day)}"
            fs.mkdirs(dir)
            val there = fs.list(dir).orEmpty().map { it.name }.toSet()
            val name = AttachPlanner.freeName(safeName(p.name)) { it in there }
            fs.upload("$dir/$name", { source.bytes.inputStream() }, executable = false)
            "$dir/$name"
        } to null
    }

    /** The vault's values; null when they can't be read, which is not the same as none. */
    private suspend fun vault(): Collection<String>? = runCatchingCancellable { vaultValues() }.getOrNull()

    companion object {
        /** The largest file a chat sends to an agent, as the largest it keeps from one. */
        const val MAX_BYTES = WorkspaceMediaSink.MAX_BYTES

        /** The largest text that goes inline (a `resource`), as an `@` file's. */
        const val MAX_EMBED = ExternalAgents.MAX_EMBED

        /** A name that stays one file name: no folders, nothing hidden. */
        fun safeName(name: String): String =
            name.substringAfterLast('/').substringAfterLast('\\').trim().trimStart('.').ifEmpty { "file" }

        private fun base64(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)

        /** No NUL byte in its first 8 KB and valid UTF-8 there: text, whatever its type says. */
        private fun looksLikeText(bytes: ByteArray): Boolean {
            val head = bytes.copyOf(minOf(bytes.size, TEXT_PROBE))
            if (head.any { it == 0.toByte() }) return false
            return runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(head)) }.isSuccess
        }

        private const val TEXT_PROBE = 8 * 1024
    }
}
