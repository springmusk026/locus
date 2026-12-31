package dev.locus.core.data.remote

import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files

/**
 * One phone folder and one machine in memory ([MemorySftp]), synced as `run_command` does: up, the [command], down,
 * each saved to a real [SyncStore]. What a pulled change replaced or deleted on the phone lands in [trash].
 */
class SyncWorld(dir: File, base: Map<String, String>, ignoreCase: Boolean = false) {
    val workspace = File(dir, "workspace").apply { mkdirs() }
    val project = File(workspace, "app").apply { mkdirs() }
    private val tmpParent = File(dir, "cache")
    val stateFile = File(dir, "state/p.json")
    val machine = MemorySftp().apply {
        dirs += listOf("/home", "/home/u", ROOT)
        this.ignoreCase = ignoreCase
    }
    val trash = mutableListOf<String>()

    /** Files told as changed on both sides, also by a sync that was cut off after. */
    val conflicts = mutableListOf<String>()
    private var clock = 1_000_000L

    /** A sync's up and down reports. */
    data class Run(val up: SyncReport, val down: SyncReport) {
        val blocked get() = (up.blocked + down.blocked).distinct()
    }

    fun write(path: String, text: String) = File(project, path).apply {
        parentFile.mkdirs()
        writeText(text)
        setLastModified(clock++ * 1000)
    }

    fun delete(path: String) = File(project, path).deleteRecursively()

    /** Renames on the phone; a name that differs only in case works on a folder that ignores case too. */
    fun rename(from: String, to: String) {
        val aside = File(project, "$from.renaming")
        check(File(project, from).renameTo(aside) && aside.renameTo(File(project, to)))
    }

    /** The phone's files, by path as the folders list them. */
    fun phone(): Map<String, String> = project.walkTopDown().filter { it.isFile }.associate { it.relativeTo(project).path to it.readText() }

    /** The phone's names as listed, files and folders. */
    fun phoneNames(): Set<String> = project.walkTopDown().filter { it != project }.map { it.relativeTo(project).path }.toSet()

    /** The machine's project files, by stored path. */
    fun remote(): Map<String, String> = machine.tree(ROOT)

    private val apply = { _: String, target: File, downloaded: File?, _: PulledChange.Kind ->
        if (target.isFile) trash += target.readText()
        if (downloaded == null) target.delete() else {
            target.parentFile.mkdirs()
            downloaded.copyTo(target, overwrite = true)
        }
        Unit
    }

    fun sync(journal: SyncJournal) = RemoteSync(SftpFs(machine), project, ROOT, SyncRules(null), emptyList(), tmpParent, workspace, journal) { conflicts += it }

    fun run(command: (MemorySftp) -> Unit = {}): Run = runBlocking {
        val store = SyncStore(stateFile)
        val state = store.load()
        val (afterUp, up) = sync(store.journal(state)).up(state)
        val saved = store.save(afterUp)
        command(machine)
        val (afterDown, down) = sync(store.journal(saved)).down(saved, apply)
        store.save(afterDown)
        Run(up, down)
    }

    /** A sync back alone, as `linux_service_log` does. */
    fun down(): SyncReport = runBlocking {
        val store = SyncStore(stateFile)
        val state = store.load()
        val (after, report) = sync(store.journal(state)).down(state, apply)
        store.save(after)
        report
    }

    fun known(): Set<String> = SyncStore(stateFile).load().files.keys

    init {
        for ((p, t) in base) write(p, t)
        run()
    }

    companion object {
        const val ROOT = "/home/u/app"

        /** Whether a folder like [dir] tells `A.txt` from `a.txt` (Linux does; macOS by default doesn't). */
        fun caseSensitive(dir: File): Boolean {
            val probe = Files.createTempDirectory(dir.toPath(), "case").toFile()
            File(probe, "a").writeText("")
            return !File(probe, "A").exists().also { probe.deleteRecursively() }
        }
    }
}
