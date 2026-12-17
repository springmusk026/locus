package dev.locus.core.linux

import dev.locus.core.model.FileTrees
import java.io.File

/**
 * What an update or reinstall carries over ([LinuxEnvironment.planUpdate]): from release [from] to [to],
 * the apk [packages] the user added, and which of the old system's own folders go to the backup.
 */
data class UpdatePlan(val from: String, val to: String, val packages: List<String>, val backedUp: List<String>)

/**
 * The files beside Linux's system in [base] (`files/linux`) that say what's installed and how an update
 * stands: the release markers, the image's own package list, the update journal and the trash
 * (docs/design/linux-setup.md, "Updates keep your home"). Linux can't name any of them.
 */
internal class SystemFiles(private val base: File) {
    private val rootfs get() = File(base, SystemCarry.CURRENT)

    /** The release markers (`.installed-<release>`); more than one only for a moment during an update. */
    fun markers(): List<File> = base.listFiles { f -> f.name.startsWith(MARKER_PREFIX) && f.isFile }?.toList().orEmpty()

    /** The installed release: [current] when its marker is there, else the newest other one, else null. */
    fun installedVersion(current: String): String? =
        markers().map { it.name.removePrefix(MARKER_PREFIX) }.let { v -> if (current in v) current else v.maxWithOrNull(VERSION_ORDER) }

    /** The marker for [release] replaces any other. */
    fun mark(release: String) {
        markers().forEach { it.delete() }
        File(base, MARKER_PREFIX + release).writeText(release)
    }

    /**
     * An update stopped partway (a swap not finished), or a marker is left with no system: Linux can't
     * start until Try again (ensureInstalled) finishes it.
     */
    fun stoppedPartway(): Boolean =
        SystemCarry.Journal.read(base)?.step == SystemCarry.Step.SWAPPING || (markers().isNotEmpty() && !FileTrees.exists(rootfs))

    /** A journal at [SystemCarry.Step.PLANNED] or [SystemCarry.Step.SWAPPING] that a new update mustn't write over. */
    fun swapUnderWay(): Boolean = SystemCarry.Journal.read(base)?.step.let { it == SystemCarry.Step.PLANNED || it == SystemCarry.Step.SWAPPING }

    /** What an update from [from] to [to] would install again and back up, read from the installed system. */
    fun plan(from: String, to: String): UpdatePlan = UpdatePlan(
        from = from,
        to = to,
        packages = ApkWorld.added(CarryFiles.readWorld(rootfs).orEmpty(), imageWorld() + LinuxInventory.BASE_SYSTEM),
        backedUp = SystemCarry.BACKED_UP.filter { FileTrees.exists(File(rootfs, it)) },
    )

    /** A system found with a home but no marker, as an update from [from] to [to] that carries it. */
    fun orphanJournal(from: String, to: String): SystemCarry.Journal {
        val plan = plan(from, to)
        return SystemCarry.Journal(SystemCarry.Journal.newStamp(), from, to, SystemCarry.Step.PLANNED, plan.packages)
    }

    /** Keeps a freshly unpacked image's `/etc/apk/world`, so a later update knows which packages were the image's own. */
    fun recordBaseWorld(root: File) {
        CarryFiles.readWorld(root)?.let { runCatching { FileTrees.replaceFile(base, SystemCarry.BASE_WORLD, it.toByteArray()) } }
    }

    /** Empties the trash on a thread of its own: what's left of an old system can be large. */
    fun emptyTrashLater() {
        if (base.list()?.any { it.startsWith(SystemCarry.TRASH) } != true) return
        kotlin.concurrent.thread(name = "linux-trash", isDaemon = true) { runCatching { SystemCarry.emptyTrash(base) } }
    }

    private fun imageWorld(): Set<String> {
        val file = File(base, SystemCarry.BASE_WORLD)
        return if (CarryFiles.isPlainFile(file)) runCatching { LinuxInventory.parseWorld(file.readText()) }.getOrDefault(emptySet()) else emptySet()
    }

    companion object {
        const val MARKER_PREFIX = ".installed-"

        /** Release strings in order, by number part (`3.9.0` before `3.24.3`), for picking the newest of several markers. */
        val VERSION_ORDER: Comparator<String> = Comparator { a, b ->
            val x = a.split('.', '-').map { it.toIntOrNull() ?: 0 }
            val y = b.split('.', '-').map { it.toIntOrNull() ?: 0 }
            (0 until maxOf(x.size, y.size)).asSequence().map { x.getOrElse(it) { 0 }.compareTo(y.getOrElse(it) { 0 }) }.firstOrNull { it != 0 } ?: 0
        }
    }
}
