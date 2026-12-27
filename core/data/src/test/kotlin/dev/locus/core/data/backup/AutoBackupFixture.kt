package dev.locus.core.data.backup

import dev.locus.core.datastore.AutoBackupPassword
import dev.locus.core.datastore.AutoBackupStore
import dev.locus.core.model.AutoBackupOutcome
import kotlinx.coroutines.CoroutineScope
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * A backup folder on disk that several installs can share, with the provider's failures on demand: a delete that
 * fails, an open that fails, a read that fails part-way.
 */
internal class DiskFolder(val dir: File) : BackupFolder {
    var lost = false
    var failDelete: (String) -> Boolean = { false }
    var failOpen: IOException? = null

    /** Thrown by the provider's stream once this many bytes were read. */
    var failReadAfter: Long? = null
    val opened = mutableListOf<String>()

    /** What the provider says a file's size is; null says nothing. */
    var sizes: (String) -> Long? = { null }

    /** Runs inside the provider's open: a provider that blocks. */
    var onOpen: () -> Unit = {}

    override fun names(): List<String> {
        if (lost) throw FolderLostException("revoked")
        return dir.listFiles().orEmpty().filter { it.isFile }.map { it.name }.sorted()
    }

    override fun create(name: String): NewBackupFile {
        if (lost) throw FolderLostException("revoked")
        val file = File(dir, name).apply { createNewFile() }
        return object : NewBackupFile {
            override fun output(): OutputStream = file.outputStream()
            override fun discard() {
                file.delete()
            }
        }
    }

    override fun open(name: String): InputStream {
        opened += name
        onOpen()
        failOpen?.let { throw it }
        val input = File(dir, name).inputStream()
        val limit = failReadAfter ?: return input
        return object : FilterInputStream(input) {
            var read = 0L
            override fun read(): Int = check { super.read().also { if (it >= 0) read++ } }
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                check { super.read(b, off, minOf(len.toLong(), limit - read).toInt()).also { if (it > 0) read += it } }
            private fun check(block: () -> Int): Int {
                if (read >= limit) throw IOException("The provider lost the connection")
                return block()
            }
        }
    }

    override fun size(name: String): Long? = sizes(name)

    override fun delete(name: String) {
        if (failDelete(name)) throw IOException("The provider refused to delete $name")
        File(dir, name).delete()
    }

    fun file(name: String) = File(dir, name)

    fun list(): List<String> = names()
}

internal const val TEST_SECRET = "correct horse battery staple"
internal const val FOLDER_URI = "content://tree/backups"
internal const val DAY = 86_400_000L
internal const val JAN_1 = 1_767_225_600_000L

/** A phone's data, as in [BackupTest]: a database that passes as SQLite, settings and agent home. */
internal fun phoneSources(tmp: TemporaryFolder, settingsDir: File? = null): BackupSources {
    val root = tmp.newFolder()
    val db = File(root, "locus.db")
    val bytes = ByteArray(4096) { (it % 251).toByte() }
    "SQLite format 3\u0000".encodeToByteArray().copyInto(bytes)
    // user_version 8, big-endian at offset 60.
    bytes[60] = 0; bytes[61] = 0; bytes[62] = 0; bytes[63] = 8
    db.writeBytes(bytes)
    val settings = File(settingsDir ?: root, "settings.json").apply { writeText("""{"customInstructions":"be brief"}""") }
    val home = File(root, "agent-home").apply { File(this, "memory").mkdirs() }
    File(home, "memory/MEMORY.md").writeText("- likes Kotlin\n")
    return BackupSources(databaseSnapshot = db, settingsFile = settings, agentHome = home, workspace = null, vault = null)
}

/** What BackupManager.backup writes, with the lowest iteration count a reader accepts. */
internal fun backupWriter(sources: BackupSources) = BackupWriter { open, password ->
    val plan = BackupArchive.plan(sources)
    val manifest = BackupManifest(appVersion = "0.1.0", appVersionCode = 1, schemaVersion = 8, createdAt = 1, sections = plan.sections)
    open().use { out ->
        BackupCrypto.encrypt(out, password, iterations = BackupCrypto.MIN_ITERATIONS).use { encrypted -> BackupArchive.write(encrypted, plan, manifest) }
    }
    true
}

/** A whole automatic backup's bytes, made with [password]. */
internal suspend fun wholeBackup(sources: BackupSources, password: String = TEST_SECRET): ByteArray {
    val out = ByteArrayOutputStream()
    backupWriter(sources).write({ out }, password.toCharArray())
    return out.toByteArray()
}

/** One install of Locus: its own store, password and clock, over [folders]. */
internal class Install(val store: AutoBackupStore, val runner: AutoBackupRunner) {
    var now = JAN_1
    var password = TEST_SECRET

    companion object {
        suspend fun make(
            tmp: TemporaryFolder,
            scope: CoroutineScope,
            folders: (String) -> BackupFolder,
            keep: Int,
            start: Long = JAN_1,
            check: UnfinishedBackupCheck = UnfinishedBackupCheck(),
            /** An existing settings file, as an earlier version left it; a new, enabled one otherwise. */
            storeFile: File? = null,
        ): Install {
            val store = AutoBackupStore.inFile(storeFile ?: File(tmp.newFolder(), "auto_backup.json"), scope)
            if (storeFile == null) store.update { it.copy(enabled = true, folderUri = FOLDER_URI, keep = keep) }
            lateinit var install: Install
            val password = object : AutoBackupPassword {
                override fun save(password: CharArray) = Unit
                override fun load() = AutoBackupPassword.Loaded.Present(install.password.toCharArray())
                override fun clear() = Unit
            }
            val alerts = object : AutoBackupAlerts {
                override fun failed(outcome: AutoBackupOutcome, message: String?) = Unit
                override fun clear() = Unit
            }
            val runner = AutoBackupRunner(store, password, backupWriter(phoneSources(tmp)), folders, { false }, alerts, { install.now }, check = check)
            install = Install(store, runner)
            install.now = start
            return install
        }
    }
}
