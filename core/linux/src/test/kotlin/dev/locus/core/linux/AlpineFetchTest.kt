package dev.locus.core.linux

import dev.locus.core.model.FileTrees
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Linux image download keeps only an image whose SHA-256 is the pinned one; read from a local file, no network. */
class AlpineFetchTest {
    private val tmp: File = Files.createTempDirectory("fetch").toFile().canonicalFile
    private val fetch = AlpineFetch(File(tmp, "linux"), "3.24.3", MutableStateFlow(LinuxStatus.NotInstalled))

    /** More than one 64 KiB chunk, so the hash runs across reads. */
    private val image = File(tmp, "image.tar.gz").apply { writeBytes(ByteArray(200_000) { (it % 251).toByte() }) }
    private val dest = File(tmp, "rootfs.tar.gz")

    @After
    fun cleanup() {
        FileTrees.delete(tmp)
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `an image with the pinned hash is kept whole, with progress up to done`() = runTest {
        val progress = mutableListOf<Float>()
        fetch.download(image.toURI().toString(), dest, sha256(image.readBytes())) { progress += it }

        assertContentEquals(image.readBytes(), dest.readBytes())
        assertEquals(1f, progress.last())
        assertEquals(progress.sorted(), progress)
    }

    @Test
    fun `an image with any other hash is deleted and refused`() = runTest {
        val wrong = sha256("something else".toByteArray())
        val e = assertFailsWith<ChecksumException> { fetch.download(image.toURI().toString(), dest, wrong) {} }

        assertFalse(dest.exists())
        assertTrue(e.message!!.contains(sha256(image.readBytes())))
    }

    @Test
    fun `every pinned image hash is a full SHA-256`() {
        AlpineImage.entries.forEach { assertTrue(Regex("[0-9a-f]{64}").matches(it.sha256), it.name) }
    }
}
