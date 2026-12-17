package dev.locus.core.linux

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.locus.core.model.NoFollowOpener
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Path

/**
 * [NoFollowOpener] on `android.system.Os` (public since API 21): `open(2)` with `O_NOFOLLOW`, and the
 * opened descriptor's real path from `/proc/self/fd/<n>`, which Locus may always read for itself.
 * Installed at startup ([dev.locus.core.model.NoFollowFiles.opener]); see
 * docs/design/linux-isolation.md, "Closing the write race".
 */
object AndroidNoFollowOpener : NoFollowOpener {
    /** rw-rw-rw- before the umask, as `File.writeText` creates files. */
    private const val MODE = 438
    private const val BYTE_MASK = 0xFF

    override fun open(path: Path, create: Boolean): NoFollowOpener.Opened {
        val flags = OsConstants.O_WRONLY or OsConstants.O_NOFOLLOW or (if (create) OsConstants.O_CREAT or OsConstants.O_EXCL else 0)
        val fd = try {
            Os.open(path.toString(), flags, MODE)
        } catch (e: ErrnoException) {
            throw when (e.errno) {
                OsConstants.EEXIST -> FileAlreadyExistsException(path.toString())
                OsConstants.ELOOP -> IOException("$path is a link", e)
                else -> IOException("Couldn't open $path: ${e.message}", e)
            }
        }
        return Opened(fd)
    }

    override fun openRead(path: Path): NoFollowOpener.Reading {
        // O_NONBLOCK so a FIFO swapped in for the file can't hold the open forever; it's refused below.
        val fd = try {
            Os.open(path.toString(), OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
        } catch (e: ErrnoException) {
            throw if (e.errno == OsConstants.ELOOP) IOException("$path is a link", e) else IOException("Couldn't open $path: ${e.message}", e)
        }
        val regular = runCatching { OsConstants.S_ISREG(Os.fstat(fd).st_mode) }.getOrDefault(false)
        if (!regular) {
            runCatching { Os.close(fd) }
            throw IOException("$path isn't a regular file")
        }
        return object : NoFollowOpener.Reading {
            override val realPath: String? = realPath(fd)

            // Reads through the descriptor; closing the stream leaves it to [close].
            override val input: InputStream = object : InputStream() {
                override fun read(): Int {
                    val one = ByteArray(1)
                    return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and BYTE_MASK
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (len == 0) return 0
                    val n = try {
                        Os.read(fd, b, off, len)
                    } catch (e: ErrnoException) {
                        throw IOException("Couldn't read: ${e.message}", e)
                    }
                    return if (n == 0) -1 else n
                }
            }

            override fun close() {
                runCatching { Os.close(fd) }
            }
        }
    }

    override fun kernelPath(dir: Path): String? = runCatching {
        val fd = Os.open(dir.toString(), OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        try {
            realPath(fd)
        } finally {
            Os.close(fd)
        }
    }.getOrNull()

    /** The kernel's path of [fd]: `ParcelFileDescriptor.dup` gives a descriptor number through public API. */
    private fun realPath(fd: FileDescriptor): String? = runCatching {
        ParcelFileDescriptor.dup(fd).use { Os.readlink("/proc/self/fd/${it.fd}") }
    }.getOrNull()

    private class Opened(private val fd: FileDescriptor) : NoFollowOpener.Opened {
        override val realPath: String? = realPath(fd)

        override fun replaceContent(bytes: ByteArray) {
            stream().write(bytes)
        }

        override fun stream(): OutputStream {
            try {
                Os.ftruncate(fd, 0)
            } catch (e: ErrnoException) {
                throw IOException("Couldn't write: ${e.message}", e)
            }
            // Writes through the descriptor; closing the stream leaves it to [close].
            return object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

                override fun write(b: ByteArray, off: Int, len: Int) {
                    try {
                        var at = off
                        while (at < off + len) at += Os.write(fd, b, at, off + len - at)
                    } catch (e: ErrnoException) {
                        throw IOException("Couldn't write: ${e.message}", e)
                    }
                }
            }
        }

        override fun close() {
            runCatching { Os.close(fd) }
        }
    }
}
