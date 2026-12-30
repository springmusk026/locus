package dev.locus.core.agent.tools

import dev.locus.core.agent.ToolException
import dev.locus.core.model.FileTrees
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/** One end of a move or copy: a path in a connected folder ([t]), or else on disk ([file]): in the workspace, or a kept copy in the trash. */
internal data class TransferEnd(val t: ConnectedFiles.Target?, val file: File?) {
    fun child(name: String) = TransferEnd(t?.child(name), file?.let { File(it, name) })
}

/**
 * The files and folders a copy has made, in order, so that one that fails can clear those and nothing else.
 * [keptNames]: the names come from a kept copy, so the storage had them once: they aren't checked before use.
 */
internal class Made(val keptNames: Boolean = false) {
    private val items = LinkedHashMap<TransferEnd, Survey.Item?>()

    operator fun plusAssign(end: TransferEnd) {
        items.getOrPut(end) { null }
    }

    operator fun contains(end: TransferEnd) = end in items

    /** Notes the file at [end] as the copy left it. */
    fun left(end: TransferEnd, item: Survey.Item?) {
        items[end] = item
    }

    /** Runs [drop] on everything made, newest first, with files as the copy left them (null: not known). */
    fun undo(drop: (TransferEnd, Survey.Item?) -> Unit) = items.entries.toList().asReversed().forEach { (end, item) -> runCatching { drop(end, item) } }
}

/** What a copy may still hold: a folder's trash copy, and what the agent copies to or from a connected folder. */
internal class CopyLimits(private var files: Int = ConnectedFiles.MAX_KEPT_FILES, private var bytes: Long = ConnectedFiles.MAX_KEPT_BYTES, private val perFile: Long = Long.MAX_VALUE) {
    /** Counts the file shown as [name], of [size] bytes as listed, before it is copied. */
    fun file(name: String, size: Long) {
        files--
        if (files < 0 || size > bytes) throw ToolException(tooLarge(name))
        if (size > perFile) throw ToolException(overFileLimit(name))
    }

    /** [input] counted as it is read: a listing may not say a size, or be out of date. */
    fun counted(name: String, input: InputStream): InputStream = object : FilterInputStream(input) {
        private var read = 0L

        override fun read(): Int = super.read().also { if (it >= 0) count(1) }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count(it) }

        private fun count(n: Int) {
            read += n
            bytes -= n
            if (bytes < 0) throw ToolException(tooLarge(name))
            if (read > perFile) throw ToolException(overFileLimit(name))
        }
    }

    private fun overFileLimit(name: String) = "'$name' is over ${perFile / MB} MB, too large to copy into a connected folder."

    companion object {
        private const val MB = 1024 * 1024

        fun tooLarge(name: String) =
            "'$name' is too large to copy (over ${ConnectedFiles.MAX_KEPT_FILES} files or ${ConnectedFiles.MAX_KEPT_BYTES / MB} MB). Ask the user to do this in their Files app."
    }
}

/**
 * One copy of a file or folder, from and to the workspace, a connected folder or the trash. Each file is streamed and
 * made new: something that is at a name already is never written into. In the workspace, reads and writes go through
 * [Workspace]'s checked calls, so no link is followed; a link is copied as a link there, and left out of a connected
 * folder, which can't hold one. What it makes is in [made]; [clear] removes that after a failure.
 */
internal class Copying(private val ws: Workspace, private val c: ConnectedFiles?, private val limits: CopyLimits?, private val made: Made = Made()) {
    var linksLeftOut = 0
        private set

    /** Sockets, pipes and the like, which hold nothing to copy. */
    var specialsLeftOut = 0
        private set

    private enum class Kind { FILE, FOLDER, LINK, SPECIAL }

    fun copy(from: TransferEnd, to: TransferEnd) {
        when (kindOf(from)) {
            Kind.FILE -> copyFile(from, to)
            Kind.FOLDER -> {
                makeFolder(to)
                for (name in names(from)) copy(from.child(name), to.child(name))
            }
            Kind.LINK -> copyLink(from.file!!, to)
            Kind.SPECIAL -> specialsLeftOut++
        }
    }

    /** Whether this copy made what is at [end]. */
    fun made(end: TransferEnd) = end in made

    /** Removes what this copy made, as far as that works: a folder stays when something else is in it by now, a file when something changed it. */
    fun clear() = made.undo { end, left ->
        if (end.t != null) c!!.dropMade(end.t, left) else ws.dropFile(end.file!!, left)
    }

    private fun kindOf(end: TransferEnd): Kind {
        if (end.t != null) return if (c!!.existing(end.t).isDirectory) Kind.FOLDER else Kind.FILE
        val attributes = Files.readAttributes(end.file!!.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        return when {
            attributes.isSymbolicLink -> Kind.LINK
            attributes.isDirectory -> Kind.FOLDER
            attributes.isRegularFile -> Kind.FILE
            else -> Kind.SPECIAL
        }
    }

    private fun names(folder: TransferEnd): List<String> {
        if (folder.t != null) return c!!.plainList(folder.t).map { it.name }
        val dir = folder.file!!
        val names = dir.list() ?: throw IOException("Couldn't list '${ws.shown(folder)}'.")
        if (!ws.isPlain(dir)) throw ToolException("'${dir.name}' was replaced with a link while it was copied.")
        return names.sorted()
    }

    private fun makeFolder(end: TransferEnd) {
        if (end.t != null) {
            c!!.mkdirs(end.t, made)
        } else {
            val missing = generateSequence(end.file!!) { it.parentFile }.takeWhile { !FileTrees.exists(it) }.toList()
            ws.makeFolder(end.file)
            missing.reversed().forEach { made += TransferEnd(null, it) }
        }
    }

    private fun copyFile(from: TransferEnd, to: TransferEnd) {
        val name = ws.shown(from)
        limits?.file(name, if (from.t != null) c!!.existing(from.t).size else from.file!!.length())
        val open = { opened(from).let { limits?.counted(name, it) ?: it } }
        if (to.t != null) {
            c!!.write(to.t, made, createNew = true, content = open)
            return
        }
        makeFolder(TransferEnd(null, to.file!!.parentFile))
        // Again for each file: one can be marked after the folder's records were copied ([Transfers.carry]).
        val origin = if (from.file == null || ws.contains(from.file)) ws.origins.of(ws.originKey(from)) else null
        open().use { input -> writeNew(to, origin) { input.copyTo(it) } }
        if (from.file != null) copyMode(from.file, to.file)
    }

    private fun writeNew(to: TransferEnd, origin: dev.locus.core.agent.FileOrigin?, write: (java.io.OutputStream) -> Unit) {
        val file = to.file!!
        if (!ws.contains(file)) {
            file.outputStream().use(write)
            return
        }
        try {
            ws.write(file, createNew = true, origin = origin) { out ->
                made += to
                write(out)
            }
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            throw ToolException("'${ws.shown(to)}' was made by something else meanwhile, so it was left alone.")
        } catch (e: IOException) {
            // It can fail between making the file and writing to it: what is there, empty, is this copy's.
            if (ws.isPlain(file) && file.isFile && file.length() == 0L) made += to
            throw e
        } finally {
            if (to in made) made.left(to, Survey.item(file))
        }
    }

    private fun opened(end: TransferEnd): InputStream = SourceStream(
        ws.shown(end),
        when {
            end.t != null -> c!!.open(end.t)
            ws.contains(end.file!!) -> ws.open(end.file)
            else -> Files.newInputStream(end.file.toPath(), LinkOption.NOFOLLOW_LINKS)
        },
    )

    /** Keeps the executable bit (scripts in a repository); a failure only loses the mode. */
    private fun copyMode(from: File, to: File) {
        runCatching {
            if (ws.isPlain(to)) Files.setPosixFilePermissions(to.toPath(), Files.getPosixFilePermissions(from.toPath(), LinkOption.NOFOLLOW_LINKS))
        }
    }

    private fun copyLink(link: File, to: TransferEnd) {
        if (to.t != null) {
            linksLeftOut++
            return
        }
        makeFolder(TransferEnd(null, to.file!!.parentFile))
        if (!ws.isPlain(to.file.parentFile)) throw ToolException("'${ws.shown(to)}' is no longer in a plain folder.")
        // Its target as text: nothing it leads to is read.
        Files.createSymbolicLink(to.file.toPath(), Files.readSymbolicLink(link.toPath()))
        made += to
        made.left(to, Survey.item(to.file))
    }
}

/** Deletes [file], which a copy made and left as [left], unless it changed since; a folder only goes when it's empty. */
private fun Workspace.dropFile(file: File, left: Survey.Item?) {
    val now = Survey.item(file) ?: return
    if ((now.isDirectory || now == left) && isPlain(file.parentFile)) file.delete()
}

/** What is read from the file shown as [name]: its errors name it, or they'd read as the destination's. */
private class SourceStream(private val name: String, input: InputStream) : FilterInputStream(input) {
    override fun read(): Int = reading { super.read() }

    override fun read(b: ByteArray, off: Int, len: Int): Int = reading { super.read(b, off, len) }

    private inline fun reading(block: () -> Int): Int = try {
        block()
    } catch (e: IOException) {
        throw ToolException("Couldn't read '$name': ${e.message ?: "the read failed"}.").apply { initCause(e) }
    }
}

/** Whether [file] is reached by its own path, with no link on the way; the trash is out of reach of programs. */
private fun Workspace.isPlain(file: File) = !contains(file) || (!FileTrees.isLink(file) && file.canonicalFile == file.absoluteFile)

/** [end] as an error names it. */
private fun Workspace.shown(end: TransferEnd): String = end.t?.path ?: end.file!!.let { if (contains(it)) stored(it) else it.name }
