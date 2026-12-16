package dev.locus.core.linux

import android.system.Os
import java.io.File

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
    /**
     * [name] as a path inside [root], or null when it must not be written: an absolute name, a `..`
     * part, or a folder on the way that leads outside [root] through a link unpacked earlier. The
     * folders are resolved (canonical paths follow links) but not the last part, so an entry replaces
     * a link at its name instead of writing through it, as tar does.
     */
    fun inside(root: File, name: String): File? {
        val clean = name.removePrefix("./")
        if (clean.startsWith("/") || clean.split('/').any { it == ".." }) return null
        val file = File(root, clean)
        val resolved = if (clean.trim('/').isEmpty() || file.name == ".") file.canonicalFile else File(file.parentFile.canonicalFile, file.name)
        return resolved.takeIf { within(root, it) }
    }

    /** What a hard link named [name] copies: a regular file inside [root], with every link on the way resolved. */
    fun source(root: File, name: String): File? =
        inside(root, name)?.canonicalFile?.takeIf { within(root, it) && it.isFile }

    private fun within(root: File, file: File) = file == root || file.path.startsWith(root.path + File.separator)

    /**
     * Whether a symlink at [name] pointing to [target] stays in the Linux system. Linux (proot) reads
     * an absolute target from the system's own `/`, so it always does; a relative one must not climb
     * above that `/` from [name]'s folder. Links are never followed while unpacking ([inside]).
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
