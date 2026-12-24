package dev.locus.core.data.remote

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.connectbot.sshlib.SftpAttributes
import org.connectbot.sshlib.SftpClient
import org.connectbot.sshlib.SftpDirectoryEntry
import org.connectbot.sshlib.SftpFileHandle
import org.connectbot.sshlib.SftpOpenFlag
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.SftpStatusCode

/** The process is gone: nothing after this runs, on either side. */
class ProcessDeath : Error("process died")

/**
 * An SFTP v3 server in memory (rename refuses an existing target), for the real [SftpFs] to talk to. Every request is
 * a numbered operation, and [trap] can cut the sync off before or after any of them: a dropped connection (that and
 * every later request fails), a cancel (Stop), or process death ([ProcessDeath]; [onDeath] runs first).
 *
 * With [ignoreCase], it is a disk that ignores case (macOS, Windows): each part of a path finds a name of any case (or
 * Unicode normalization, as APFS does), and names keep the spelling they were made with. A rename onto an existing name is refused, also one that differs
 * only in case (OpenSSH renames a file with link()). Folders rename with what is in them; rmdir needs an empty one;
 * anything below a plain file is "no such file".
 */
class MemorySftp : SftpClient {
    enum class Mode { FAIL, CANCEL, DEATH }

    enum class When { BEFORE, AFTER }

    data class Trap(val at: Int, val whenever: When, val mode: Mode)

    class Node(var bytes: ByteArray, var mtime: Int, var mode: Int = 0x81a4)

    val files = sortedMapOf<String, Node>()

    /** Paths nothing can be renamed to, and folders that can't be removed, as when a program holds them. */
    val refused = mutableSetOf<String>()

    /** Folders of [dirs] that are really links to one: listed and lstat-ed as a link. */
    val links = mutableSetOf<String>()
    val dirs = sortedSetOf<String>()

    /** Paths resolve whatever the case of each part ([real]). */
    var ignoreCase = false
    private val handles = mutableMapOf<SftpFileHandle, String>()
    private var nextHandle = 0
    var clock = 1_000

    /** The clock stands still: everything is written in the same second. */
    var frozen = false

    /** The steps, in seconds, the disk keeps times in (FAT: 2). */
    var step = 1

    private fun tick() = if (frozen) clock else ++clock

    /** Operations so far (requests, and what [phoneOp] counts). */
    var ops = 0
    var trap: Trap? = null
    var job: Job? = null
    var onDeath: () -> Unit = {}

    /** Runs right before the request it names ("rename:<from>" or "open:<path>"), once. */
    val hooks = mutableMapOf<String, () -> Unit>()
    private var dead = false
    private var dropped = false

    fun put(path: String, text: String) {
        val at = real(path)
        dirs += parents(at)
        files[at] = Node(text.toByteArray(), tick())
    }

    fun text(path: String) = files[real(path)]?.bytes?.toString(Charsets.UTF_8)

    /** [path] as stored: with [ignoreCase], each part that exists in another case is spelled as it was made. */
    fun real(path: String): String {
        if (!ignoreCase) return path
        var at = ""
        for (part in path.trim('/').split('/')) {
            val want = "$at/$part"
            at = if (want in dirs || want in files) {
                want
            } else {
                (dirs.asSequence() + files.keys.asSequence()).firstOrNull { it.substringBeforeLast('/') == at && RemoteNames.fold(it.substringAfterLast('/')) == RemoteNames.fold(part) } ?: want
            }
        }
        return at
    }

    private fun exists(path: String) = path in files || path in dirs

    private fun under(path: String, root: String) = path == root || path.startsWith("$root/")

    /** The project's files under [root] (not the sync's part files and backups), as path to text. */
    fun tree(root: String) = files.filterKeys { it.startsWith("$root/") && !it.substringAfterLast('/').startsWith(".locus-") }
        .mapKeys { it.key.removePrefix("$root/") }.mapValues { it.value.bytes.toString(Charsets.UTF_8) }

    /** Clears the traps and brings the connection back, as a new sync would. */
    fun reconnect() {
        trap = null
        dead = false
        dropped = false
        job = null
    }

    private fun parents(path: String): List<String> {
        val parts = path.trim('/').split('/').dropLast(1)
        return (1..parts.size).map { "/" + parts.take(it).joinToString("/") }
    }

    /** A step on the phone (applying a pulled change), numbered and trapped as a request is; a cancel lands at the next request. */
    fun <T> phoneOp(block: () -> T): T {
        if (dead) throw ProcessDeath()
        val i = ops++
        val t = trap?.takeIf { it.at == i }
        // Cancelled before the step: it never runs, as a cancel at a suspension point right before it would.
        if (t != null && t.whenever == When.BEFORE) {
            springNow(t.mode)
            if (t.mode == Mode.CANCEL) cancelled()
        }
        if (dropped) throw java.io.IOException("connection lost")
        val r = block()
        if (t != null && t.whenever == When.AFTER) springNow(t.mode)
        return r
    }

    private fun cancelled(): Nothing = throw CancellationException("cancelled")

    private fun springNow(mode: Mode) {
        when (mode) {
            Mode.FAIL -> throw java.io.IOException("failed on the phone")
            Mode.DEATH -> {
                onDeath()
                dead = true
                throw ProcessDeath()
            }
            Mode.CANCEL -> job?.cancel()
        }
    }

    private suspend fun <T> step(block: () -> T): T {
        if (dead) throw ProcessDeath()
        val i = ops++
        val t = trap?.takeIf { it.at == i }
        if (t != null && t.whenever == When.BEFORE) spring(t.mode)
        if (dropped) throw java.io.IOException("connection lost")
        val r = block()
        if (t != null && t.whenever == When.AFTER) spring(t.mode)
        return r
    }

    private suspend fun spring(mode: Mode) {
        when (mode) {
            Mode.FAIL -> dropped = true
            Mode.DEATH -> {
                onDeath()
                dead = true
                throw ProcessDeath()
            }
            Mode.CANCEL -> {
                job?.cancel()
                // Inside NonCancellable (the renames, a close) this goes on, as a real request would.
                currentCoroutineContext().ensureActive()
            }
        }
    }

    private fun err(code: SftpStatusCode = SftpStatusCode.FAILURE): SftpResult.ServerError = SftpResult.ServerError(code, code.toString())
    private fun <T> ok(v: T): SftpResult<T> = SftpResult.Success(v)
    private fun attrs(n: Node) = SftpAttributes(n.bytes.size.toLong(), null, null, n.mode, null, n.mtime - n.mtime % step)
    private val dirAttrs = SftpAttributes(0, null, null, 0x41ed, null, 0)
    private val linkAttrs = SftpAttributes(0, null, null, 0xa1ff, null, 0)

    override val protocolVersion = 3
    override val extensions: Set<String> = emptySet()
    override val isOpen = true

    override suspend fun open(path: String, flags: Set<SftpOpenFlag>, attrs: SftpAttributes): SftpResult<SftpFileHandle> = step {
        hooks.remove("open:$path")?.invoke()
        val at = real(path)
        val parent = at.substringBeforeLast('/')
        when {
            SftpOpenFlag.WRITE in flags && parent !in dirs -> err(SftpStatusCode.NO_SUCH_FILE)
            SftpOpenFlag.WRITE in flags && at in dirs -> err()
            SftpOpenFlag.WRITE in flags -> {
                if (SftpOpenFlag.TRUNCATE in flags || at !in files) files[at] = Node(ByteArray(0), tick())
                ok(handle(at))
            }
            at in files -> ok(handle(at))
            else -> err(SftpStatusCode.NO_SUCH_FILE)
        }
    }

    private fun handle(path: String): SftpFileHandle =
        SftpFileHandle::class.java.getConstructor(ByteArray::class.java).newInstance("h${nextHandle++}".toByteArray()).also { handles[it] = path }

    private fun pathOf(handle: SftpFileHandle): String = handles.getValue(handle)

    override suspend fun close(handle: SftpFileHandle): SftpResult<Unit> = step { ok(Unit) }

    override suspend fun read(handle: SftpFileHandle, offset: Long, length: Int): SftpResult<ByteArray> = step {
        val bytes = files[pathOf(handle)]?.bytes ?: ByteArray(0)
        if (offset >= bytes.size) err(SftpStatusCode.EOF) else ok(bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + length)))
    }

    override suspend fun write(handle: SftpFileHandle, offset: Long, data: ByteArray): SftpResult<Unit> = step {
        val node = files.getValue(pathOf(handle))
        val out = node.bytes.copyOf(maxOf(node.bytes.size, (offset + data.size).toInt()))
        data.copyInto(out, offset.toInt())
        node.bytes = out
        node.mtime = tick()
        ok(Unit)
    }

    override suspend fun stat(path: String) = attrsAt(path) { dirAttrs }

    override suspend fun lstat(path: String) = attrsAt(path, ::listed)

    /** A folder of [dirs] as its parent lists it: a link is a link. */
    private fun listed(dir: String) = if (dir in links) linkAttrs else dirAttrs

    private suspend fun attrsAt(path: String, folder: (String) -> SftpAttributes): SftpResult<SftpAttributes> = step {
        val at = real(path)
        files[at]?.let { ok(attrs(it)) } ?: if (at in dirs) ok(folder(at)) else err(SftpStatusCode.NO_SUCH_FILE)
    }

    override suspend fun fstat(handle: SftpFileHandle): SftpResult<SftpAttributes> = step { ok(attrs(files.getValue(pathOf(handle)))) }

    override suspend fun setstat(path: String, attrs: SftpAttributes): SftpResult<Unit> = step {
        files[real(path)]?.let { n -> attrs.permissions?.let { n.mode = 0x8000 or it }; attrs.mtime?.let { n.mtime = it } }
        ok(Unit)
    }

    override suspend fun fsetstat(handle: SftpFileHandle, attrs: SftpAttributes): SftpResult<Unit> = step { ok(Unit) }

    override suspend fun listdir(path: String): SftpResult<List<SftpDirectoryEntry>> = step {
        val at = real(path)
        if (at !in dirs) {
            err(SftpStatusCode.NO_SUCH_FILE)
        } else {
            val sub = dirs.filter { it.substringBeforeLast('/') == at }.map { SftpDirectoryEntry(it.substringAfterLast('/'), "d", listed(it)) }
            val own = files.filterKeys { it.substringBeforeLast('/') == at }.map { (p, n) -> SftpDirectoryEntry(p.substringAfterLast('/'), "-", attrs(n)) }
            ok(sub + own)
        }
    }

    override suspend fun opendir(path: String): SftpResult<SftpFileHandle> = err()
    override suspend fun readdir(handle: SftpFileHandle): SftpResult<List<SftpDirectoryEntry>> = err()

    override suspend fun mkdir(path: String, attrs: SftpAttributes): SftpResult<Unit> = step {
        val at = real(path)
        val parent = at.substringBeforeLast('/')
        when {
            exists(at) -> err()
            // Below a plain file, or a missing folder.
            parent.isNotEmpty() && parent !in dirs -> err(SftpStatusCode.NO_SUCH_FILE)
            else -> { dirs += at; ok(Unit) }
        }
    }

    override suspend fun rmdir(path: String): SftpResult<Unit> = step {
        val at = real(path)
        val empty = dirs.none { it != at && under(it, at) } && files.keys.none { under(it, at) }
        if (at in dirs && empty && at !in refused) { dirs.remove(at); ok(Unit) } else err()
    }

    override suspend fun remove(path: String): SftpResult<Unit> = step {
        if (files.remove(real(path)) != null) ok(Unit) else err(SftpStatusCode.NO_SUCH_FILE)
    }

    override suspend fun rename(oldPath: String, newPath: String): SftpResult<Unit> = step {
        hooks.remove("rename:$oldPath")?.invoke()
        val from = real(oldPath)
        val to = real(newPath)
        when {
            // An existing target is refused: a file, a folder, or the same one in another case.
            to in refused || !exists(from) || exists(to) || to.substringBeforeLast('/') !in dirs -> err()
            from in files -> { files[to] = files.remove(from)!!; ok(Unit) }
            else -> {
                val movedDirs = dirs.filter { under(it, from) }
                dirs.removeAll(movedDirs.toSet())
                dirs += movedDirs.map { to + it.removePrefix(from) }
                for (p in files.keys.filter { under(it, from) }) files[to + p.removePrefix(from)] = files.remove(p)!!
                ok(Unit)
            }
        }
    }

    override suspend fun copyData(readHandle: SftpFileHandle, readOffset: Long, length: Long, writeHandle: SftpFileHandle, writeOffset: Long, extra: Long): SftpResult<Unit> = err()
    override suspend fun realpath(path: String): SftpResult<String> = ok(path)
    override suspend fun readlink(path: String): SftpResult<String> = err()
    override suspend fun symlink(linkPath: String, targetPath: String): SftpResult<Unit> = err()
    override fun close() = Unit
}

/** Thrown on purpose: what a sync cut off ends with. */
fun Throwable.isInterruption() = this is ProcessDeath || this is CancellationException || this is java.io.IOException || this is dev.locus.core.agent.ToolException
