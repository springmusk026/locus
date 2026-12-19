package dev.locus.core.linux

import dev.locus.core.model.FileTrees
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.IOException

/**
 * Putting a new Linux system in place while keeping what the user made in the old one
 * (docs/design/linux-setup.md, "Updates keep your home"). Works on the folders under `files/linux`
 * with renames only, so nothing the user owns is copied, read or followed:
 *
 * 1. The new system is unpacked beside the old one ([STAGED]); the old one keeps working until then.
 * 2. [swap]: the old system steps aside ([OLD]), the new one takes its place ([CURRENT]), the home
 *    folders ([KEPT]) move into it, and the old system's own settings and programs ([BACKED_UP]) move
 *    into a backup folder in the kept home ([BACKUP]). Never copied over the new system. What's left of
 *    the old system goes to the trash ([TRASH]), which [emptyTrash] deletes off the caller's thread.
 * 3. The packages the user added ([ApkWorld.added]) and the coding agents Locus installed are installed
 *    again by the caller, from the [Journal].
 *
 * Each step is recorded in a [Journal] before it starts, and [swap] can be run again from any point it
 * stopped at (the app killed, the phone off), so an interrupted update either never touched the old
 * system or finishes on the next start; no step deletes anything the user owns before it has moved.
 */
object SystemCarry {
    /** The system Linux runs. */
    const val CURRENT = "alpine"

    /** A new system being unpacked, not used yet. */
    const val STAGED = "alpine.new"

    /** The old system while its home folders move out, then deleted. */
    const val OLD = "alpine.old"

    /** The [Journal], beside the system. */
    const val JOURNAL = "update.json"

    /** A finished update's journal once its summary is dismissed ([Journal.writeKept]). */
    const val KEPT_JOURNAL = "update-kept.json"

    /** What's left of an old system, renamed out of the way before it's deleted (`alpine.trash-<n>`). */
    const val TRASH = "alpine.trash-"

    /** The base image's `/etc/apk/world`, recorded when it was unpacked (packages the user didn't add). */
    const val BASE_WORLD = "base-world"

    /**
     * Moved into the new system as they are: the home folders, and a backup folder made at the
     * system's top when `/root` couldn't take it ([backupDir]). Each moves as one rename, links inside
     * (and hard links) as they are.
     */
    val KEPT = listOf("root", "home", "locus-backup")

    /**
     * What the user may have changed in the old system's own files: its settings (`/etc`), programs
     * installed outside apk (`/usr/local`, `/opt`), served files (`/srv`) and program data
     * (`/var/lib`, databases among them). Kept in the backup, never put back over the new system:
     * their files were made for the old release. In the backup each is one folder named by
     * [backupName] (`usr-local`), so nothing is created below a folder Linux could have planted.
     */
    val BACKED_UP = listOf("etc", "usr/local", "opt", "srv", "var/lib")

    /** Where the backup goes in the new system, by [Journal.stamp]: in `/root`, which the next update keeps too. */
    const val BACKUP = "root/locus-backup"

    /** Where the backup goes when `/root` isn't a plain folder (the user replaced it with a link). */
    const val BACKUP_FALLBACK = "locus-backup"

    /** The name [path] (one of [BACKED_UP]) has in the backup folder: `usr/local` is `usr-local`. */
    fun backupName(path: String) = path.replace('/', '-')


    /** Where an update is. */
    enum class Step {
        /** Downloading and unpacking the new system beside the old one; the old one is untouched. */
        PLANNED,

        /** Swapping the systems over ([swap]); finished on the next start if it stopped. */
        SWAPPING,

        /** The new system is in place; the packages and agents are being installed again. */
        REINSTALLING,

        /** Finished; kept until the user has seen the summary. */
        DONE,
    }

    /**
     * One update, from Alpine [from] to [to] (the same for a reinstall). [packages] are the apk names
     * the user added and [agents] the coding agents' ids, installed again in that order; [done] and
     * [failed] (name to the reason, apk's own line) say how each went. [backup] is the backup folder
     * as Linux sees it and [backedUp] what's in it.
     */
    data class Journal(
        val stamp: String,
        val from: String,
        val to: String,
        val step: Step,
        val packages: List<String> = emptyList(),
        val agents: List<String> = emptyList(),
        val done: List<String> = emptyList(),
        val failed: Map<String, String> = emptyMap(),
        val backup: String? = null,
        val backedUp: List<String> = emptyList(),
    ) {
        /** Packages and agents not installed yet (failed ones included, so Try again retries them). */
        val pendingPackages: List<String> get() = packages.filterNot { it in done }
        val pendingAgents: List<String> get() = agents.filterNot { agentKey(it) in done }

        fun toJson(): String = buildJsonObject {
            put("stamp", stamp)
            put("from", from)
            put("to", to)
            put("step", step.name)
            putJsonArray("packages") { packages.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("agents") { agents.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("done") { done.forEach { add(JsonPrimitive(it)) } }
            putJsonObject("failed") { failed.forEach { (k, v) -> put(k, v) } }
            backup?.let { put("backup", it) }
            putJsonArray("backedUp") { backedUp.forEach { add(JsonPrimitive(it)) } }
        }.toString()

        companion object {
            /** The key an agent's id has in [done] and [failed], apart from package names. */
            fun agentKey(id: String) = "agent:$id"

            /** Null when [text] isn't a journal (damaged, or from a newer Locus). */
            fun parse(text: String): Journal? = runCatching {
                val o = kotlinx.serialization.json.Json.parseToJsonElement(text) as JsonObject
                fun str(k: String) = o[k]?.jsonPrimitive?.contentOrNull
                fun list(k: String) = (o[k] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                Journal(
                    stamp = str("stamp")!!,
                    from = str("from")!!,
                    to = str("to")!!,
                    step = Step.valueOf(str("step")!!),
                    packages = list("packages"),
                    agents = list("agents"),
                    done = list("done"),
                    failed = (o["failed"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() }.orEmpty(),
                    backup = str("backup"),
                    backedUp = list("backedUp"),
                )
            }.getOrNull()

            /** The journal in [base], or null when no update is under way (or it can't be read). */
            fun read(base: File): Journal? = readFile(File(base, JOURNAL))

            /**
             * The last update's journal kept after its summary was dismissed ([writeKept]), so what it
             * couldn't put back still shows as missing; null when there's none.
             */
            fun readKept(base: File): Journal? = readFile(File(base, KEPT_JOURNAL))

            /** Keeps [journal] after its summary is dismissed, or forgets it when null. */
            fun writeKept(base: File, journal: Journal?) {
                if (journal == null) File(base, KEPT_JOURNAL).delete() else FileTrees.replaceFile(base, KEPT_JOURNAL, journal.toJson().toByteArray())
            }

            private fun readFile(file: File): Journal? {
                val readable = CarryFiles.isPlainFile(file) && file.length() <= MAX_JOURNAL
                return if (readable) runCatching { parse(file.readText()) }.getOrNull() else null
            }

            /** Writes [journal] to [base], replacing the last one through a rename, so a crash leaves one or the other. */
            fun write(base: File, journal: Journal) = FileTrees.replaceFile(base, JOURNAL, journal.toJson().toByteArray())

            fun delete(base: File) {
                File(base, JOURNAL).delete()
            }

            /**
             * A new update's stamp: when it started (sortable, safe in a path), and a random part, so no
             * folder Linux made ahead of time can have the backup folder's name.
             */
            fun newStamp(now: java.util.Date = java.util.Date()): String =
                java.text.SimpleDateFormat("yyyy-MM-dd-HHmmss", java.util.Locale.ROOT).format(now) + "-" +
                    java.util.UUID.randomUUID().toString().take(STAMP_RANDOM)
        }
    }

    /**
     * Swaps the systems in [base] over (see the class), from wherever an earlier try stopped, and
     * returns [journal] at [Step.REINSTALLING] with where the backup is. Renames within one folder
     * tree, so each move is all or nothing. A home folder or backed-up folder whose parent in the old
     * system is a link is left alone (moving through it would move a folder outside Linux). Throws
     * [IOException] when a move fails; running it again carries on.
     */
    fun swap(base: File, journal: Journal): Journal {
        val current = File(base, CURRENT)
        val old = File(base, OLD)
        promote(base)
        if (FileTrees.exists(old)) {
            KEPT.forEach { carry(old, current, it) }
            val dir = backupDir(current, journal.stamp) ?: throw IOException("No folder for the backup in the new system.")
            BACKED_UP.forEach { path ->
                val from = File(old, path)
                // Renamed straight into the backup folder: no folder is made on the way, and rename doesn't follow a link at its destination.
                if (CarryFiles.parentsArePlain(old, path) && FileTrees.exists(from)) CarryFiles.move(from, File(dir, backupName(path)))
            }
            toTrash(base)
        }
        // Where the backup is, also when an earlier try made it (and this one found the old system gone).
        val dir = listOf(BACKUP, BACKUP_FALLBACK).map { File(current, "$it/${journal.stamp}") }.firstOrNull { CarryFiles.isPlainDir(it) }
        val backup = dir?.let { "/" + it.relativeTo(current).invariantSeparatorsPath }
        val backedUp = dir?.let { d -> BACKED_UP.filter { FileTrees.exists(File(d, backupName(it))) } }.orEmpty()
        return journal.copy(step = Step.REINSTALLING, backup = backup, backedUp = backedUp)
    }

    /** The swap's first two renames: the old system aside, the staged one in its place (each skipped once done). */
    private fun promote(base: File) {
        val current = File(base, CURRENT)
        val staged = File(base, STAGED)
        val old = File(base, OLD)
        if (FileTrees.exists(staged)) {
            if (FileTrees.exists(current)) {
                // An earlier try moved the old system aside already only if current is gone, so OLD can't be here.
                if (FileTrees.exists(old)) throw IOException("Both the old system and a system set aside are present.")
                CarryFiles.move(current, old)
            }
            CarryFiles.move(staged, current)
        }
        if (!FileTrees.exists(current)) throw IOException("The new system isn't there.")
    }

    /**
     * Puts an update that stopped back in order, on start: one still [Step.PLANNED] never touched the
     * old system, so its staged system is deleted and the journal dropped (null); one [Step.SWAPPING]
     * is finished ([swap]). Any other journal is returned as it is. [onSwapped] runs after a finished
     * swap, to write the files Locus manages and the version marker.
     */
    fun recover(base: File, onSwapped: (Journal) -> Unit = {}): Journal? {
        val journal = Journal.read(base)
        if (journal == null || journal.step == Step.REINSTALLING || journal.step == Step.DONE) {
            clearLeftovers(base)
            return journal
        }
        return when (journal.step) {
            Step.PLANNED -> {
                abandon(base)
                null
            }
            Step.SWAPPING -> if (!FileTrees.exists(File(base, STAGED)) && !FileTrees.exists(File(base, CURRENT)) && FileTrees.exists(File(base, OLD))) {
                // Stopped between setting the old system aside and moving the new one in, and the new one is gone: put the old one back.
                CarryFiles.move(File(base, OLD), File(base, CURRENT))
                Journal.delete(base)
                null
            } else swap(base, journal).also {
                onSwapped(it)
                Journal.write(base, it)
            }
            else -> journal
        }
    }

    /**
     * With no swap under way: a staged system is deleted (it never held anything of the user's), and an
     * old system left beside the current one (its delete failed) goes to the trash, so it can't block
     * the next update. One left with no current system is put back.
     */
    fun clearLeftovers(base: File) {
        val staged = File(base, STAGED)
        if (FileTrees.exists(staged)) FileTrees.delete(staged)
        val old = File(base, OLD)
        if (!FileTrees.exists(old)) return
        if (FileTrees.exists(File(base, CURRENT))) toTrash(base) else CarryFiles.move(old, File(base, CURRENT))
    }

    /** Deletes what [swap] and [clearLeftovers] put in the trash (links removed as links, never followed). */
    fun emptyTrash(base: File) {
        base.listFiles { f -> f.name.startsWith(TRASH) }?.forEach { FileTrees.delete(it) }
    }

    /** Moves the old system out of the way under a name no later update uses, for [emptyTrash]. */
    private fun toTrash(base: File) {
        CarryFiles.move(File(base, OLD), File(base, TRASH + System.nanoTime()))
    }

    /** Drops an update that hadn't started swapping: the staged system and the journal go, the old system stays. */
    fun abandon(base: File) {
        FileTrees.delete(File(base, STAGED))
        Journal.delete(base)
    }

    /**
     * The backup folder for [stamp] in [current], made if needed: [BACKUP] when every folder on the way
     * is a plain folder, else [BACKUP_FALLBACK]; null when neither is (nothing is created through a link).
     */
    internal fun backupDir(current: File, stamp: String): File? =
        listOf(BACKUP, BACKUP_FALLBACK).firstNotNullOfOrNull { CarryFiles.plainDirs(current, "$it/$stamp") }

    /** Moves [old]/[name] into [current], replacing the new system's own (empty) one. */
    private fun carry(old: File, current: File, name: String) {
        val from = File(old, name)
        if (!FileTrees.exists(from)) return
        val to = File(current, name)
        FileTrees.delete(to)
        CarryFiles.move(from, to)
    }

    private const val MAX_JOURNAL = 1024L * 1024
    private const val STAMP_RANDOM = 6
}
