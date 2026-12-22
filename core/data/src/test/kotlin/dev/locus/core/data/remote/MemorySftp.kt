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
 */
class MemorySftp : SftpClient {
    enum class Mode { FAIL, CANCEL, DEATH }

    enum class When { BEFORE, AFTER }

    data class Trap(val at: Int, val whenever: When, val mode: Mode)

    class Node(var bytes: ByteArray, var mtime: Int, var mode: Int = 0x81a4)

    val files = sortedMapOf<String, Node>()
    val dirs = sortedSetOf<String>()
    private val handles = mutableMapOf<SftpFileHandle, String>()
    private var nextHandle = 0
    var clock = 1_000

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
        dirs += parents(path)
        files[path] = Node(text.toByteArray(), ++clock)
    }

    fun text(path: String) = files[path]?.bytes?.toString(Charsets.UTF_8)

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
    private fun attrs(n: Node) = SftpAttributes(n.bytes.size.toLong(), null, null, n.mode, null, n.mtime)
    private val dirAttrs = SftpAttributes(0, null, null, 0x41ed, null, 0)

    override val protocolVersion = 3
    override val extensions: Set<String> = emptySet()
    override val isOpen = true

    override suspend fun open(path: String, flags: Set<SftpOpenFlag>, attrs: SftpAttributes): SftpResult<SftpFileHandle> = step {
        hooks.remove("open:$path")?.invoke()
        val parent = path.substringBeforeLast('/')
        when {
            SftpOpenFlag.WRITE in flags && parent !in dirs -> err(SftpStatusCode.NO_SUCH_FILE)
            SftpOpenFlag.WRITE in flags -> {
                if (SftpOpenFlag.TRUNCATE in flags || path !in files) files[path] = Node(ByteArray(0), ++clock)
                ok(handle(path))
            }
            path in files -> ok(handle(path))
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
        node.mtime = ++clock
        ok(Unit)
    }

    override suspend fun stat(path: String) = lstat(path)

    override suspend fun lstat(path: String): SftpResult<SftpAttributes> = step {
        files[path]?.let { ok(attrs(it)) } ?: if (path in dirs) ok(dirAttrs) else err(SftpStatusCode.NO_SUCH_FILE)
    }

    override suspend fun fstat(handle: SftpFileHandle): SftpResult<SftpAttributes> = step { ok(attrs(files.getValue(pathOf(handle)))) }

    override suspend fun setstat(path: String, attrs: SftpAttributes): SftpResult<Unit> = step {
        files[path]?.let { n -> attrs.permissions?.let { n.mode = 0x8000 or it } }
        ok(Unit)
    }

    override suspend fun fsetstat(handle: SftpFileHandle, attrs: SftpAttributes): SftpResult<Unit> = step { ok(Unit) }

    override suspend fun listdir(path: String): SftpResult<List<SftpDirectoryEntry>> = step {
        if (path !in dirs) {
            err(SftpStatusCode.NO_SUCH_FILE)
        } else {
            val sub = dirs.filter { it.substringBeforeLast('/') == path }.map { SftpDirectoryEntry(it.substringAfterLast('/'), "d", dirAttrs) }
            val own = files.filterKeys { it.substringBeforeLast('/') == path }.map { (p, n) -> SftpDirectoryEntry(p.substringAfterLast('/'), "-", attrs(n)) }
            ok(sub + own)
        }
    }

    override suspend fun opendir(path: String): SftpResult<SftpFileHandle> = err()
    override suspend fun readdir(handle: SftpFileHandle): SftpResult<List<SftpDirectoryEntry>> = err()

    override suspend fun mkdir(path: String, attrs: SftpAttributes): SftpResult<Unit> = step {
        if (path in dirs || path in files) err() else { dirs += path; ok(Unit) }
    }

    override suspend fun rmdir(path: String): SftpResult<Unit> = step { if (dirs.remove(path)) ok(Unit) else err() }

    override suspend fun remove(path: String): SftpResult<Unit> = step {
        if (files.remove(path) != null) ok(Unit) else err(SftpStatusCode.NO_SUCH_FILE)
    }

    override suspend fun rename(oldPath: String, newPath: String): SftpResult<Unit> = step {
        hooks.remove("rename:$oldPath")?.invoke()
        if (newPath in files || oldPath !in files) {
            err()
        } else {
            files[newPath] = files.remove(oldPath)!!
            ok(Unit)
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
