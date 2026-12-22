package dev.locus.core.agent.home

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/**
 * Writes [text] to [file] whole or not at all: a temporary file beside it, then renamed over it, so a reader (a new
 * chat's prompt, another save) never sees half of it and a crash or a full disk leaves the old version (#566, #744).
 * Each write makes its own temporary file, created exclusively under a short name of [AtomicTemps]'s reserved form,
 * so two writers of one file never share one and a long file name still fits. It's deleted when the write fails.
 */
internal fun writeAtomically(file: File, text: String) = writeAtomically(file, text.toByteArray())

/** [writeAtomically] for bytes (a file bundled with an imported skill). */
internal fun writeAtomically(file: File, bytes: ByteArray) {
    val tmp = Files.createTempFile(file.absoluteFile.parentFile.toPath(), AtomicTemps.PREFIX, AtomicTemps.SUFFIX)
    try {
        Files.write(tmp, bytes)
        Files.move(tmp, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (e: IOException) {
        Files.deleteIfExists(tmp)
        throw e
    }
}

/**
 * The temporary files [writeAtomically] makes in agent-home (`.locus-<number>.tmp`), and the `.<name>.tmp` ones memory
 * notes used before. Neither ends in `.md` or `.json`, so no note, connector or persona file is ever taken from one.
 * One is only left by a process that died mid-write: [sweep] deletes those, and backups leave them out (one in
 * `connectors/` can hold a key in an address that the backup's scrubbing, which reads `.json` files, never sees).
 */
object AtomicTemps {
    const val PREFIX = ".locus-"
    const val SUFFIX = ".tmp"

    /** A name [writeAtomically] makes: exactly the prefix, a number and the suffix. */
    private val OURS = Regex("""(.*/)?\.locus-\d+\.tmp""")

    /** A memory note's old temporary file, only in the global or a project's own memory folder: a skill can have a `memory/` too. */
    private val OLD_NOTE = Regex("""(projects/[^/]+/)?memory/\.[^/]+\.tmp""")

    /** Whether [path], relative to agent-home, is such a temporary file. */
    fun isTemp(path: String): Boolean = OURS.matches(path) || OLD_NOTE.matches(path)

    /** Makes agent-home [home]'s [folders] and clears what earlier runs left in it ([sweep]); a sweep that fails is left for the next start. */
    fun prepare(home: File, folders: List<File>) {
        folders.forEach { it.mkdirs() }
        runCatching { sweep(home, System.currentTimeMillis()) }
    }

    /**
     * Deletes the temporary files in agent-home [home] older than [before] (so one a write is making now stays), outside
     * `history/`, never following a link. For [AgentHome]'s start, before anything reads or seals the files.
     */
    fun sweep(home: File, before: Long) {
        home.walkTopDown()
            .onEnter { it == home || (it.name != "history" || it.parentFile != home) && !Files.isSymbolicLink(it.toPath()) }
            .filter { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) && isTemp(it.relativeTo(home).path) && it.lastModified() < before }
            .forEach { it.delete() }
    }
}
