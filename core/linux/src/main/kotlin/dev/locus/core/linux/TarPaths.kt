package dev.locus.core.linux

import android.system.Os
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * An archive Locus won't unpack: truncated, a header it can't read, or metadata too large to hold.
 * [message] says which, in English; the screen says the download is damaged and to install again.
 */
open class TarException(message: String) : java.io.IOException(message), EngineTextError {
    override val text: EngineText = EngineText.Res(R.string.linux_error_archive_damaged)
}

/** The archive stops partway through an entry: an incomplete download or a damaged file, never a finished system. */
class TarTruncatedException(message: String) : TarException(message)

/** The file-system calls [Tar] needs that `java.io` lacks; Android's [Os] on the phone, java.nio in tests. */
internal interface TarFs {
    fun chmod(path: String, mode: Int)
    fun symlink(target: String, path: String)
    /** The permission bits of [path], or null when they can't be read. */
    fun mode(path: String): Int?

    object Android : TarFs {
        override fun chmod(path: String, mode: Int) = Os.chmod(path, mode)
        override fun symlink(target: String, path: String) = Os.symlink(target, path)
        override fun mode(path: String): Int? = runCatching { Os.stat(path).st_mode and PERMISSION_BITS }.getOrNull()
    }

    companion object {
        /** rwx for owner, group and others: what's kept of an entry's mode (no setuid, setgid or sticky). */
        const val PERMISSION_BITS = 0x1ff
    }
}

/**
 * Where an archive entry may go: always inside the root filesystem being unpacked
 * (docs/design/linux-setup.md, "Unpacking"). Paths are archive paths, `/`-separated.
 */
internal object TarPaths {
    /** The most links one path may go through, as Linux's own limit (ELOOP after 40). */
    private const val MAX_LINKS = 40

    /**
     * Where entry [name] goes, or null when it must not be written: an absolute name, a `..` part, or
     * a loop of links. Links unpacked earlier are followed the way Linux will see them ([resolve]),
     * except a link at the name itself, which the entry replaces instead of writing through, as tar does.
     */
    fun inside(root: File, name: String): File? {
        val clean = name.removePrefix("./")
        if (clean.startsWith("/") || clean.split('/').any { it == ".." }) return null
        return resolve(root, clean, followLast = false)
    }

    /** What a hard link to [name] copies: a regular file inside [root], every link on the way followed. */
    fun source(root: File, name: String): File? {
        val clean = name.removePrefix("./")
        if (clean.startsWith("/") || clean.split('/').any { it == ".." }) return null
        return resolve(root, clean, followLast = true)?.takeIf { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
    }

    /**
     * [path] resolved as Linux (proot) resolves it inside the system, with [root] as `/`: an absolute
     * link target starts again from [root], and `..` stops at it. So the result is always inside
     * [root], and no folder on the way to it is a link (canonical paths would follow absolute links to
     * the phone's own `/` instead). [followLast] follows a link at the last part too. Null for a loop.
     */
    fun resolve(root: File, path: String, followLast: Boolean): File? {
        val pending = ArrayDeque(path.split('/'))
        val parts = ArrayList<String>()
        var links = 0
        while (pending.isNotEmpty() && links <= MAX_LINKS) {
            val part = pending.removeFirst()
            val last = pending.none { it.isNotEmpty() && it != "." }
            val target = step(root, parts, part, follow = followLast || !last)
            if (target != null) {
                links++
                if (target.startsWith("/")) parts.clear()
                target.split('/').asReversed().forEach(pending::addFirst)
            }
        }
        return if (links > MAX_LINKS) null else File(root, parts.joinToString("/"))
    }

    /** Takes [part] onto [parts]; returns a link's target instead when [part] is a link to [follow]. */
    private fun step(root: File, parts: MutableList<String>, part: String, follow: Boolean): String? {
        when (part) {
            "", "." -> Unit
            ".." -> parts.removeLastOrNull()
            else -> {
                val here = File(root, (parts + part).joinToString("/")).toPath()
                if (follow && Files.isSymbolicLink(here)) return Files.readSymbolicLink(here).toString()
                parts += part
            }
        }
        return null
    }

    /**
     * Whether a symlink at [name] pointing to [target] stays in the Linux system. Linux (proot) reads
     * an absolute target from the system's own `/`, so it always does; a relative one must not climb
     * above that `/` from [name]'s folder. A link is only ever followed inside the system ([resolve]).
     */
    fun linkStaysInside(name: String, target: String): Boolean {
        if (target.isEmpty() || target.startsWith("/")) return target.isNotEmpty()
        var depth = name.removePrefix("./").split('/').count { it.isNotEmpty() && it != "." } - 1
        var lowest = depth
        target.split('/').forEach { part ->
            when (part) {
                "", "." -> Unit
                ".." -> depth--
                else -> depth++
            }
            lowest = minOf(lowest, depth)
        }
        return lowest >= 0
    }
}
