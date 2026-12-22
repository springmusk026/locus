package dev.locus.core.ondevice

import dev.locus.core.ondevice.gguf.DownloadException
import dev.locus.core.ondevice.gguf.FakeModelNetwork
import dev.locus.core.ondevice.gguf.FakeResponse
import dev.locus.core.ondevice.gguf.GgufTransfer
import dev.locus.core.ondevice.gguf.ModelHttp
import dev.locus.core.ondevice.gguf.ModelNetwork
import dev.locus.core.ondevice.gguf.SeenRequest
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * LiteRT-LM model downloads (docs/design/llamacpp.md, "LiteRT-LM downloads"): resume, restart,
 * which failures retry by themselves, promotion into place and the installed marker.
 */
class LiteRtDownloadTest {
    private val dir: File = Files.createTempDirectory("models").toFile()
    private val content = ByteArray(300_000) { (it * 31 % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
    private val model = OnDeviceModel("tiny", "Tiny", "", "https://huggingface.co/a/b/resolve/main/tiny.litertlm", content.size.toLong(), sha, minRamGb = 0)

    @After
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun download(handler: (SeenRequest) -> FakeResponse): Pair<LiteRtDownload, FakeModelNetwork> {
        val network = FakeModelNetwork(handler)
        return LiteRtDownload(GgufTransfer(ModelHttp(network)), dir) to network
    }

    private fun LiteRtDownload.go() = runBlocking { run(model, onVerifying = {}) { _, _ -> } }

    /** A server that honours Range like Hugging Face's CDN. */
    private val ranged: (SeenRequest) -> FakeResponse = { req ->
        val from = req.headers["Range"]?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
        if (from == null) {
            FakeResponse(200, content, mapOf("Content-Length" to "${content.size}"))
        } else {
            FakeResponse(206, content.copyOfRange(from, content.size), mapOf("Content-Range" to "bytes $from-${content.size - 1}/${content.size}"))
        }
    }

    @Test
    fun `a finished download is moved into place with a marker naming its checksum`() {
        val (d, _) = download(ranged)
        d.go()
        assertTrue(content.contentEquals(d.file(model).readBytes()))
        assertEquals(sha, d.marker(model).readText())
        assertFalse(d.part(model).exists())
        assertTrue(d.installed(model))
    }

    @Test
    fun `a partial file resumes with Range when the server supports it`() {
        val (d, network) = download(ranged)
        d.part(model).writeBytes(content.copyOf(100_000))
        d.go()
        assertEquals("bytes=100000-", network.requests.single().headers["Range"])
        assertTrue(d.installed(model))
    }

    @Test
    fun `a server that ignores Range restarts the file cleanly`() {
        val (d, _) = download { FakeResponse(200, content, mapOf("Content-Length" to "${content.size}")) }
        d.part(model).writeBytes(ByteArray(100_000) { 7 }) // junk that must not stay at the front
        d.go()
        assertTrue(content.contentEquals(d.file(model).readBytes()))
    }

    @Test
    fun `a resume at the wrong offset is never spliced in and starts over next time`() {
        val (d, _) = download { FakeResponse(206, content, mapOf("Content-Range" to "bytes 0-${content.size - 1}/${content.size}")) }
        d.part(model).writeBytes(content.copyOf(100_000))
        val e = assertFailsWith<DownloadException> { d.go() }
        assertTrue(e.autoRetry)
        assertFalse(d.part(model).exists())
    }

    @Test
    fun `server errors and lost connections retry by themselves, a missing file does not`() {
        val (d503, _) = download { FakeResponse(503) }
        assertTrue(assertFailsWith<DownloadException> { d503.go() }.autoRetry)
        val (d404, _) = download { FakeResponse(404) }
        assertFalse(assertFailsWith<DownloadException> { d404.go() }.autoRetry)
        val (d400, _) = download { FakeResponse(400) }
        assertFalse(assertFailsWith<DownloadException> { d400.go() }.autoRetry)
        val (offline, _) = download { throw java.net.SocketTimeoutException("read timed out") }
        assertTrue(assertFailsWith<DownloadException> { offline.go() }.autoRetry)
    }

    @Test
    fun `a checksum mismatch deletes the file and waits for the user`() {
        val (d, _) = download { FakeResponse(200, content.copyOf().also { it[5] = 0 }) }
        val e = assertFailsWith<DownloadException> { d.go() }
        assertFalse(e.autoRetry)
        assertTrue(e.retryable)
        assertFalse(d.part(model).exists())
        assertFalse(d.installed(model))
    }

    /** A server whose file is [shortBy] bytes shorter than the catalogue says (upstream replaced it), honouring Range. */
    private fun replacedFile(shortBy: Int): (SeenRequest) -> FakeResponse = { req ->
        val other = content.copyOf(content.size - shortBy)
        val from = req.headers["Range"]?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
        if (from == null) {
            FakeResponse(200, other, mapOf("Content-Length" to "${other.size}"))
        } else {
            FakeResponse(206, other.copyOfRange(from, other.size), mapOf("Content-Range" to "bytes $from-${other.size - 1}/${other.size}"))
        }
    }

    @Test
    fun `a partial file stays as it was when the server's file has another size, and the next try resumes it`() {
        val partial = content.copyOf(100_000)
        val (d, _) = download(replacedFile(shortBy = 1000))
        d.part(model).writeBytes(partial)
        val e = assertFailsWith<DownloadException> { d.go() }
        assertFalse(e.autoRetry)
        assertTrue(partial.contentEquals(d.part(model).readBytes()), "the good bytes are untouched")
        assertFalse(d.installed(model))

        val (again, network) = download(ranged)
        again.go()
        assertEquals("bytes=100000-", network.requests.single().headers["Range"])
        assertTrue(again.installed(model))
        assertTrue(content.contentEquals(again.file(model).readBytes()))
        assertFalse(again.part(model).exists())
    }

    @Test
    fun `a whole file of the wrong length writes no partial file, and the next try installs`() {
        val (d, _) = download(replacedFile(shortBy = 1000))
        val e = assertFailsWith<DownloadException> { d.go() }
        assertFalse(e.autoRetry)
        assertFalse(d.part(model).exists())
        assertFalse(d.installed(model))

        val (again, _) = download(ranged)
        again.go()
        assertTrue(again.installed(model))
        assertTrue(content.contentEquals(again.file(model).readBytes()))
    }

    @Test
    fun `transient failures are counted per download, across restarts, until reset`() {
        val counts = TransientFailures(dir)
        assertEquals(1, counts.record("tiny"))
        assertEquals(2, TransientFailures(dir).record("tiny"), "kept in a file, so a new process counts on")
        assertEquals(0, counts.count("other"))
        counts.reset("tiny")
        assertEquals(0, counts.count("tiny"))
        val transient = DownloadException("broke")
        assertTrue(DownloadRetry.retryLater(transient, 1))
        assertFalse(DownloadRetry.retryLater(transient, DownloadRetry.MAX_ATTEMPTS))
        assertFalse(DownloadRetry.retryLater(DownloadException("gone", retryable = false), 1))
    }

    @Test
    fun `a verified file that can't be moved into place is a failure, and the check is kept`() {
        val (d, _) = download(ranged)
        // Something non-empty is at the model's name, so the move fails.
        File(d.file(model), "blocker").apply { parentFile.mkdirs(); writeText("x") }
        val e = assertFailsWith<DownloadException> { d.go() }
        assertTrue("moved into place" in e.message.orEmpty())
        assertFalse(d.installed(model))
        assertFalse(d.marker(model).exists())
        assertEquals(content.size.toLong(), d.part(model).length(), "the checked file is kept for another try")
    }

    @Test
    fun `a stale, empty or mismatched marker doesn't count as installed`() {
        val (d, _) = download(ranged)
        d.file(model).writeBytes(content)
        d.marker(model).writeText("")
        assertFalse(d.installed(model))
        d.marker(model).writeText("0".repeat(64))
        assertFalse(d.installed(model), "a marker from another version of the model")
        d.marker(model).writeText(sha.uppercase() + "\n")
        assertTrue(d.installed(model))
        d.file(model).writeBytes(content.copyOf(10))
        assertFalse(d.installed(model), "a file of the wrong size")
        d.file(model).delete()
        assertFalse(d.installed(model))
    }

    @Test
    fun `a cancel that surfaces as a broken connection stays a cancel`() = runBlocking {
        val network = object : ModelNetwork {
            override suspend fun <T> get(url: Url, headers: Map<String, String>, block: suspend (ModelNetwork.Response) -> T): T {
                currentCoroutineContext().job.cancel()
                throw java.io.IOException("Canceled")
            }
            override suspend fun refusal(url: Url): String? = null
        }
        val d = LiteRtDownload(GgufTransfer(ModelHttp(network)), dir)
        var caught: Throwable? = null
        val job = launch { try { d.run(model, {}) { _, _ -> } } catch (e: Throwable) { caught = e; throw e } }
        job.join()
        assertTrue(caught is CancellationException, "got $caught")
        assertNull(d.file(model).takeIf { it.exists() })
    }
}
