package dev.locus.core.linux

import dev.locus.core.model.FileTrees
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The rootfs extractor with crafted archives (docs/design/linux-setup.md, "Unpacking"): valid archives
 * unpack as before; nothing lands outside the destination; a cut-short or forged archive fails clearly.
 */
class TarTest {
    private val base: File = Files.createTempDirectory("tar").toFile().canonicalFile
    private val root = File(base, "rootfs").apply { mkdirs() }
    private val outside = File(base, "outside").apply { mkdirs(); File(this, "secret").writeText("app data") }

    @After
    fun cleanup() {
        FileTrees.delete(base)
    }

    /** java.nio in place of android.system.Os, which JVM tests don't have; records chmods (Os.chmod follows links). */
    private object JvmFs : TarFs {
        val chmods = mutableListOf<String>()
        override fun chmod(path: String, mode: Int) {
            chmods += File(path).canonicalPath
        }
        override fun symlink(target: String, path: String) {
            Files.createSymbolicLink(File(path).toPath(), File(target).toPath())
        }
        override fun mode(path: String): Int? = null
    }

    private fun extract(bytes: ByteArray, checkCancelled: () -> Unit = {}) = Tar.extract(ByteArrayInputStream(bytes), root, JvmFs, checkCancelled)

    private fun isLink(f: File) = Files.isSymbolicLink(f.toPath())

    @Test
    fun `a valid archive unpacks files, folders, links and long names`() {
        val longDir = "usr/" + "d".repeat(120)
        val archive = TarBuilder()
            .dir("./etc/")
            .file("./etc/alpine-release", "3.24.3\n")
            .file("./bin/busybox", "ELF")
            .symlink("./bin/sh", "/bin/busybox")
            .symlink("./lib/libz.so", "libz.so.1")
            .hardLink("./bin/ash", "./bin/busybox")
            .longLink("../" + "x".repeat(110)).longName("$longDir/link").symlink("ignored", "ignored")
            .longName("$longDir/file").file("ignored", "long")
            .end()
        extract(archive)
        assertEquals("3.24.3\n", File(root, "etc/alpine-release").readText())
        assertEquals("ELF", File(root, "bin/ash").readText())
        assertFalse(isLink(File(root, "bin/ash")), "a hard link becomes a copy")
        assertEquals("/bin/busybox", Files.readSymbolicLink(File(root, "bin/sh").toPath()).toString())
        assertEquals("libz.so.1", Files.readSymbolicLink(File(root, "lib/libz.so").toPath()).toString())
        assertEquals("long", File(root, "$longDir/file").readText())
        // A long link and a long name for one entry, link first (as GNU tar writes them): both apply.
        assertEquals("../" + "x".repeat(110), Files.readSymbolicLink(File(root, "$longDir/link").toPath()).toString())
    }

    @Test
    fun `entries with dot-dot or an absolute name are refused`() {
        extract(TarBuilder().file("../outside/evil", "x").file("/etc/passwd", "x").file("ok", "fine").end())
        assertFalse(File(outside, "evil").exists())
        assertFalse(File(root, "etc/passwd").exists(), "an absolute name isn't moved inside either")
        assertEquals("fine", File(root, "ok").readText())
    }

    @Test
    fun `a file is never written through a link that leads outside`() {
        extract(TarBuilder().symlink("out", outside.path).file("out/pwned", "x").end())
        assertFalse(File(outside, "pwned").exists())
        assertTrue(File(root, outside.path.removePrefix("/") + "/pwned").isFile, "read as Linux reads it, inside the system")
    }

    @Test
    fun `a file replaces a link at its own name instead of writing through it`() {
        extract(TarBuilder().symlink("secret", File(outside, "secret").path).file("secret", "replaced").symlink("etc/hosts", "/etc/real").file("etc/hosts", "127.0.0.1").end())
        assertEquals("app data", File(outside, "secret").readText())
        assertFalse(isLink(File(root, "secret")))
        assertEquals("replaced", File(root, "secret").readText())
        assertFalse(isLink(File(root, "etc/hosts")))
        assertEquals("127.0.0.1", File(root, "etc/hosts").readText())
    }

    @Test
    fun `a hard link is checked when it's made, after a later link moved its folder`() {
        // d/f is checked before d exists; then d becomes a link to the app's own files.
        val archive = TarBuilder()
            .file("etc/passwd", "root:x:0:0")
            .hardLink("d/f", "etc/passwd")
            .symlink("d", outside.path)
            .end()
        extract(archive)
        assertFalse(File(outside, "f").exists(), "written outside the system")
        // Linux reads the absolute link from the system's own /, so the copy lands there.
        assertEquals("root:x:0:0", File(root, outside.path.removePrefix("/") + "/f").readText())
    }

    @Test
    fun `a hard link replaces a dangling link at its name instead of writing through it`() {
        val archive = TarBuilder()
            .file("etc/passwd", "root:x:0:0")
            .symlink("x", File(outside, "new").path)
            .hardLink("x", "etc/passwd")
            .end()
        extract(archive)
        assertFalse(File(outside, "new").exists())
        assertFalse(isLink(File(root, "x")))
        assertEquals("root:x:0:0", File(root, "x").readText())
    }

    @Test
    fun `a folder entry replaces a link at its name and never changes what it points at`() {
        JvmFs.chmods.clear()
        extract(TarBuilder().symlink("data", outside.path).dir("data").end())
        assertFalse(isLink(File(root, "data")))
        assertTrue(File(root, "data").isDirectory)
        assertFalse(outside.canonicalPath in JvmFs.chmods, "chmod followed the link to the app's folder")
    }

    @Test
    fun `entries under an absolute link land where Linux will look for them`() {
        val archive = TarBuilder()
            .dir("usr/lib")
            .symlink("lib", "/usr/lib")
            .file("lib/libc.so", "ELF")
            .hardLink("bin/libc-copy", "lib/libc.so")
            .end()
        extract(archive)
        assertEquals("ELF", File(root, "usr/lib/libc.so").readText())
        assertEquals("ELF", File(root, "bin/libc-copy").readText())
    }

    @Test
    fun `links resolve with the system's root as slash and a loop is refused`() {
        val sys = File(base, "sys").apply { mkdirs() }
        Files.createSymbolicLink(File(sys, "up").toPath(), File("../../..").toPath())
        Files.createSymbolicLink(File(sys, "loop").toPath(), File("loop").toPath())
        assertEquals(File(sys, "etc"), TarPaths.resolve(sys, "up/etc", followLast = false))
        assertEquals(null, TarPaths.resolve(sys, "loop/x", followLast = false))
    }

    @Test
    fun `an entry with no name is a clear error`() {
        assertFailsWith<TarException> { extract(TarBuilder().file("", "x").end()) }
    }

    @Test
    fun `a relative symlink that climbs above the system's root is refused`() {
        extract(TarBuilder().symlink("a/up", "../../outside").symlink("a/ok", "../etc").end())
        assertFalse(Files.exists(File(root, "a/up").toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue(isLink(File(root, "a/ok")))
    }

    @Test
    fun `hard links may only copy a file inside the destination`() {
        val archive = TarBuilder()
            .hardLink("stolen", "../outside/secret")
            .symlink("door", outside.path + "/secret")
            .hardLink("stolen2", "door")
            .end()
        extract(archive)
        assertFalse(File(root, "stolen").exists())
        assertFalse(File(root, "stolen2").exists())
    }

    @Test
    fun `a payload shorter than its header says is a truncation error`() {
        val archive = TarBuilder().file("big", "x".repeat(1_000)).end()
        val cut = archive.copyOf(512 + 100)
        assertFailsWith<TarTruncatedException> { extract(cut) }
    }

    @Test
    fun `an archive that ends mid-header or before its padding is a truncation error`() {
        val archive = TarBuilder().file("a", "hello").file("b", "world").end()
        assertFailsWith<TarTruncatedException> { extract(archive.copyOf(1024 + 200)) }
        assertFailsWith<TarTruncatedException> { extract(archive.copyOf(512 + 5)) }
    }

    @Test
    fun `a stream that ends cleanly between entries is the end of the archive`() {
        val archive = TarBuilder().file("a", "hello").build()
        extract(archive)
        assertEquals("hello", File(root, "a").readText())
    }

    @Test
    fun `a stream that answers zero bytes still makes progress and ends`() {
        val archive = TarBuilder().file("a", "x".repeat(70_000)).end()
        Tar.extract(ZeroThenByte(archive), root, JvmFs)
        assertEquals(70_000, File(root, "a").length())
        // Cut short, the same stream ends in an error instead of spinning.
        assertFailsWith<TarTruncatedException> { Tar.extract(ZeroThenByte(archive.copyOf(600)), File(base, "r2"), JvmFs) }
    }

    @Test
    fun `a long name record with an absurd size is refused before allocating`() {
        val forged = TarBuilder().header("././@LongLink", 'L', size = 1L shl 33).build()
        val e = assertFailsWith<TarException> { extract(forged) }
        assertTrue("long name" in e.message.orEmpty())
        val base256 = TarBuilder().header("././@LongLink", 'K', size = 0, base256Size = Long.MAX_VALUE / 2).build()
        assertFailsWith<TarException> { extract(base256) }
    }

    @Test
    fun `a damaged size field is a clear error`() {
        val bad = TarBuilder().header("a", '0', size = 0, rawSize = "12x4").build()
        assertFailsWith<TarException> { extract(bad) }
    }

    @Test
    fun `cancelling stops while writing and while skipping entries`() {
        class Stop : RuntimeException()
        var checks = 0
        val big = TarBuilder().file("big", "x".repeat(1_000_000)).end()
        assertFailsWith<Stop> { extract(big) { if (++checks > 3) throw Stop() } }
        assertTrue(File(root, "big").length() < 1_000_000)

        checks = 0
        val skipped = TarBuilder().file("../refused", "x".repeat(1_000_000)).end()
        assertFailsWith<Stop> { Tar.extract(ByteArrayInputStream(skipped), File(base, "r3"), JvmFs) { if (++checks > 3) throw Stop() } }
    }

    /** Answers every bulk read with 0 bytes; single-byte reads work. */
    private class ZeroThenByte(bytes: ByteArray) : InputStream() {
        private val inner = ByteArrayInputStream(bytes)
        override fun read(): Int = inner.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = 0
    }
}

/** Writes ustar archives byte by byte, forged fields included. */
internal class TarBuilder {
    private val out = ByteArrayOutputStream()

    fun dir(name: String) = header(name, '5', size = 0)

    fun file(name: String, content: String): TarBuilder {
        val bytes = content.toByteArray()
        header(name, '0', size = bytes.size.toLong())
        data(bytes)
        return this
    }

    fun symlink(name: String, target: String) = header(name, '2', size = 0, link = target)

    fun hardLink(name: String, target: String) = header(name, '1', size = 0, link = target)

    fun longName(name: String) = long('L', name)

    fun longLink(target: String) = long('K', target)

    private fun long(type: Char, value: String): TarBuilder {
        val bytes = value.toByteArray() + 0.toByte()
        header("././@LongLink", type, size = bytes.size.toLong())
        data(bytes)
        return this
    }

    fun header(name: String, type: Char, size: Long, link: String = "", rawSize: String? = null, base256Size: Long? = null): TarBuilder {
        val h = ByteArray(512)
        fun put(text: String, at: Int) = text.toByteArray().copyInto(h, at)
        put(name.take(100), 0)
        put("0000755", 100)
        put("0000000", 108)
        put("0000000", 116)
        if (base256Size != null) {
            h[124] = 0x80.toByte()
            for (i in 0 until 8) h[135 - i] = (base256Size ushr (8 * i)).toByte()
        } else {
            put(rawSize ?: "%011o".format(size), 124)
        }
        put("00000000000", 136)
        h[156] = type.code.toByte()
        put(link.take(100), 157)
        put("ustar\u000000", 257)
        for (i in 148 until 156) h[i] = ' '.code.toByte()
        put("%06o\u0000 ".format(h.sumOf { it.toInt() and 0xff }), 148)
        out.write(h)
        return this
    }

    private fun data(bytes: ByteArray) {
        out.write(bytes)
        val pad = (512 - bytes.size % 512) % 512
        out.write(ByteArray(pad))
    }

    /** With the two zero blocks that end an archive. */
    fun end(): ByteArray = out.toByteArray() + ByteArray(1024)

    /** Without them: a stream that just stops between entries. */
    fun build(): ByteArray = out.toByteArray()
}
