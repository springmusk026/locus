package dev.locus.core.data

import dev.locus.core.model.JvmNoFollowOpener
import dev.locus.core.model.NoFollowFiles
import dev.locus.core.model.NoFollowOpener
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * A Linux program racing Locus's reads (docs/design/linux-isolation.md, "Closing the read race"), as
 * core/agent's WorkspaceReadRaceTest stages it: the installed opener behaves as the Android one does (it
 * reports where each descriptor really is) and, once [armed], swaps a folder for a link at exactly the
 * next read's open, and back after it. Every link is real. [close] puts the previous opener back.
 */
internal class ReadRace : AutoCloseable {
    private val saved = NoFollowFiles.opener

    /** Whether the armed swap happened: the read went through [NoFollowFiles.opener]. */
    var raced = false
        private set

    /** How many files were opened for reading through the opener. */
    var opens = 0
        private set

    private var swap: Pair<File, File>? = null

    init {
        NoFollowFiles.opener = object : NoFollowOpener by JvmNoFollowOpener {
            override fun kernelPath(dir: Path): String = dir.toRealPath().toString()

            override fun openRead(path: Path): NoFollowOpener.Reading {
                opens++
                val (folder, to) = swap.also { swap = null } ?: return reporting(path)
                raced = true
                val aside = File(folder.parentFile, folder.name + ".real")
                Files.move(folder.toPath(), aside.toPath())
                Files.createSymbolicLink(folder.toPath(), to.toPath())
                try {
                    return reporting(path)
                } finally {
                    Files.delete(folder.toPath())
                    Files.move(aside.toPath(), folder.toPath())
                }
            }
        }
    }

    /** Swaps [folder] for a link to [to] at the next read's open. */
    fun arm(folder: File, to: File) {
        swap = folder to to
    }

    private fun reporting(path: Path): NoFollowOpener.Reading {
        val inner = JvmNoFollowOpener.read(path)
        val real = path.toRealPath().toString()
        return object : NoFollowOpener.Reading by inner {
            override val realPath: String = real
        }
    }

    override fun close() {
        NoFollowFiles.opener = saved
    }
}
