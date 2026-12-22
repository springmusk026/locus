package dev.locus.core.data.remote

import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * The uploads of one [SyncUp], several at once over the one connection: a project of small files is bound by round
 * trips (open, write, close, setstat, rename, stat each), not by bandwidth. Results land in [done], [changed] (another
 * file was there: left), [secret] (a snapshot held a vault value) and [swapped] (a folder was swapped for a link).
 */
internal class SyncUpload(private val sync: RemoteSync, private val journal: SyncJournal, private val swapped: MutableCollection<String>) {
    /** One file to upload: the [change], over [expected], from [file] (checked again right before). */
    data class Plan(val change: SyncUp.Change, val expected: Expected, val known: Boolean, val file: File? = null) {
        val path get() = change.path
        val intent get() = SyncState.Pending(SyncState.Pending.Kind.UPLOAD, change.hash, change.local.size, change.local.mtime)
    }

    val done: MutableMap<String, SyncState.Synced> = ConcurrentHashMap()
    val changed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val secret: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** For snapshots of files edited while they were read; made on first use. */
    private val session = lazy { sync.newSession() }

    suspend fun send(sends: List<Plan>, total: Int, onProgress: (done: Int, total: Int) -> Unit) {
        // On disk before anything is made or written on the machine.
        journal.intents(sends.associate { it.path to it.intent }, durable = true)
        val folders = sends.map { sync.remote(it.path).substringBeforeLast('/') }.distinct()
        SftpTransfer.forEachConcurrent(folders, SftpTransfer.PARALLEL_REQUESTS) { sync.fs.mkdirs(it) }
        val count = java.util.concurrent.atomic.AtomicInteger()
        onProgress(0, total)
        try {
            SftpTransfer.forEachConcurrent(sends, RemoteSync.PARALLEL_FILES) { p ->
                one(p)
                onProgress(count.incrementAndGet(), total)
            }
        } finally {
            if (session.isInitialized()) session.value.deleteRecursively()
        }
    }

    private suspend fun one(p: Plan) {
        val synced = try {
            place(p, checkNotNull(p.file))
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // The SFTP client may wrap what its source threw; only Locus's own refusals are caught here.
            when {
                sync.isLink(e) -> swapped += p.path
                e.causes<RemoteChangedException>() -> changed += p.path
                else -> throw e
            }
            null
        }
        if (synced != null) {
            done[p.path] = synced
            journal.agreed(p.path, synced)
        } else {
            journal.settled(p.path)
        }
    }

    /**
     * Uploads [source] if what is read is what was hashed. A file edited since is never placed half old, half
     * new: its upload stops before the rename, and a snapshot of it goes instead ([snapshot]).
     */
    private suspend fun place(p: Plan, source: File): SyncState.Synced? = try {
        val stat = sync.fs.upload(sync.remote(p.path), { HashCheckedInput(sync.open(source), p.change.hash) }, source.canExecute(), p.expected)
        SyncState.Synced(p.change.hash, p.change.local.size, p.change.local.mtime, stat.size, stat.mtime)
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        if (!e.causes<HashCheckedInput.ChangedException>()) throw e
        snapshot(p, source)
    }

    /**
     * A copy of [source] in private storage, checked for secrets again, hashed and journaled, then uploaded: the
     * machine's content always has a journaled hash. Agreed with phone stamps no file has, so the phone's file is
     * hashed again at the next sync and uploaded if it has changed since the copy.
     */
    private suspend fun snapshot(p: Plan, source: File): SyncState.Synced? {
        val snap = File.createTempFile("snap", ".part", session.value)
        try {
            sync.open(source).use { input -> snap.outputStream().use { input.copyTo(it) } }
            if (snap.inputStream().use { SyncRules.containsSecret(it, sync.secrets) }) {
                secret += p.path
                return null
            }
            val hash = RemoteSync.sha256(snap)
            val size = snap.length()
            journal.intents(mapOf(p.path to SyncState.Pending(SyncState.Pending.Kind.UPLOAD, hash, size, RemoteSync.REHASH)), durable = true)
            val stat = sync.fs.upload(sync.remote(p.path), { HashCheckedInput(snap.inputStream(), hash) }, source.canExecute(), p.expected)
            return SyncState.Synced(hash, size, RemoteSync.REHASH, stat.size, stat.mtime)
        } finally {
            snap.delete()
        }
    }
}

internal inline fun <reified T : Throwable> Throwable.causes(): Boolean = generateSequence(this) { it.cause }.any { it is T }

/**
 * [input] hashed as it is read. At its end (or when closed before), a hash other than [expected] throws
 * [ChangedException], so the upload reading it stops before its rename: the file changed since it was hashed.
 */
internal class HashCheckedInput(input: InputStream, private val expected: String) : FilterInputStream(input) {
    class ChangedException : java.io.IOException("The file changed while it was uploaded.")

    private val digest = MessageDigest.getInstance("SHA-256")
    private var checked = false

    override fun read(): Int {
        val b = super.read()
        if (b < 0) check() else digest.update(b.toByte())
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, len)
        if (n < 0) check() else digest.update(b, off, n)
        return n
    }

    /** Read through, so what is skipped is hashed too. */
    override fun skip(n: Long): Long {
        val buffer = ByteArray(minOf(n, SKIP_BUFFER).toInt().coerceAtLeast(1))
        val read = read(buffer, 0, buffer.size)
        return maxOf(read, 0).toLong()
    }

    override fun markSupported() = false

    override fun close() {
        try {
            if (!checked) check()
        } finally {
            super.close()
        }
    }

    private fun check() {
        if (checked) return
        checked = true
        if (RemoteSync.hex(digest) != expected) throw ChangedException()
    }

    private companion object {
        const val SKIP_BUFFER = 64L * 1024
    }
}
