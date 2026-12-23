package dev.locus.feature.settings.ondevice

import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import dev.locus.core.ondevice.ModelDownloadWorker
import dev.locus.core.ondevice.DownloadOutcome
import dev.locus.core.ondevice.DownloadRetry
import dev.locus.core.ondevice.ModelState
import dev.locus.core.ondevice.OnDeviceCatalog
import dev.locus.core.ondevice.OnDeviceModels
import dev.locus.core.ondevice.gguf.GgufDownloadState
import dev.locus.core.ondevice.gguf.GgufDownloadWorker
import dev.locus.core.ondevice.gguf.GgufDownloads
import dev.locus.core.ondevice.gguf.GgufErrorText
import dev.locus.core.ondevice.gguf.GgufModels
import dev.locus.core.ondevice.gguf.GgufOffer
import dev.locus.core.ondevice.gguf.GgufReader
import dev.locus.core.ondevice.gguf.ModelNetwork
import dev.locus.core.testing.TestGraph
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Found on the phone: a download whose install threw stayed on "Checking…" forever, and retrying it
 * stored a second copy ("-2"). A failure of any kind must end in a visible failed state, and the same
 * file is never kept twice.
 */
class GgufInstallTest {
    /** A small valid GGUF: a qwen2 header with no tensors, padded. */
    private val gguf: ByteArray = run {
        val o = ByteArrayOutputStream()
        fun u32(v: Long) = o.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array())
        fun u64(v: Long) = o.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array())
        fun str(s: String) = s.toByteArray().let { u64(it.size.toLong()); o.write(it) }
        val kvs = listOf("general.architecture" to "qwen2", "general.name" to "Tiny", "tokenizer.chat_template" to "{% if tools %}{{ tools }}{% endif %}")
        u32(GgufReader.MAGIC.toLong()); u32(3); u64(0); u64(kvs.size.toLong())
        kvs.forEach { (k, v) -> str(k); u32(8); str(v) }
        o.write(ByteArray(4096))
        o.toByteArray()
    }
    private val sha = MessageDigest.getInstance("SHA-256").digest(gguf).joinToString("") { "%02x".format(it) }

    /** Its own scope, so the graph's background work never holds the test open. */
    private fun graph(@Suppress("UNUSED_PARAMETER") caller: kotlinx.coroutines.CoroutineScope) =
        TestGraph(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default))

    private fun ggufDir(g: TestGraph) = File(g.context.filesDir, "gguf")
    private fun ggufFiles(g: TestGraph) = ggufDir(g).listFiles().orEmpty().filter { it.name.endsWith(".gguf") }.map { it.name }.sorted()

    private fun part(g: TestGraph, name: String) = File(g.context.filesDir, name).apply { writeBytes(gguf) }

    @Test
    fun theSameFileTwiceIsKeptOnce() = runBlocking {
        val g = graph(this)
        val first = g.ggufModels.adopt(part(g, "a.part"), "tiny-Q4_K_M.gguf", "a/b@1234567", sha, verified = true)
        val secondPart = part(g, "b.part")
        val second = g.ggufModels.adopt(secondPart, "tiny-Q4_K_M.gguf", "a/b@1234567", sha, verified = true)
        assertEquals(first.id, second.id)
        assertEquals(listOf("tiny-q4_k_m.gguf"), ggufFiles(g), "no -2 copy")
        assertFalse(secondPart.exists(), "the second download is dropped")
        assertEquals(1, g.ggufModels.models.value.size)
    }

    @Test
    fun anUnrecordedFileIsRecoveredNotCopied() = runBlocking {
        val g = graph(this)
        // What the bug left: the file moved into files/gguf/, its record never written.
        ggufDir(g).mkdirs()
        File(ggufDir(g), "tiny-q4_k_m.gguf").writeBytes(gguf)
        g.ggufModels.recoverOrphans() // also run at start; whichever runs first records it
        val recovered = g.ggufModels.models.value.single()
        assertEquals(sha, recovered.sha256)
        assertFalse(recovered.verified, "unverified until a matching download vouches for it")
        // Retrying the download installs nothing new and vouches for the file.
        val again = g.ggufModels.adopt(part(g, "c.part"), "tiny-Q4_K_M.gguf", "a/b@1234567", sha, verified = true)
        assertEquals(recovered.id, again.id)
        assertTrue(g.ggufModels.model(again.id)!!.verified)
        assertEquals(listOf("tiny-q4_k_m.gguf"), ggufFiles(g))
    }

    @Test
    fun aDuplicateLeftByTheBugIsFreed() = runBlocking {
        val g = graph(this)
        ggufDir(g).mkdirs()
        File(ggufDir(g), "tiny-q4_k_m.gguf").writeBytes(gguf)
        File(ggufDir(g), "tiny-q4_k_m-2.gguf").writeBytes(gguf)
        g.ggufModels.recoverOrphans()
        assertEquals(1, g.ggufModels.models.value.size)
        assertEquals(listOf("tiny-q4_k_m.gguf"), ggufFiles(g), "the -2 copy is deleted")
    }

    @Test
    fun aFileThatFailsItsChecksStaysOutOfTheModels() = runBlocking {
        val g = graph(this)
        val bad = File(g.context.filesDir, "bad.part").apply { writeBytes(gguf.copyOf(8)) }
        runCatching { g.ggufModels.adopt(bad, "bad.gguf", "x", "00", verified = false) }
        assertTrue(ggufFiles(g).isEmpty(), "nothing is moved before the checks pass")
        assertTrue(bad.exists(), "left for the caller to delete or retry")
    }

    private val offline = object : ModelNetwork {
        override suspend fun <T> get(url: Url, headers: Map<String, String>, block: suspend (ModelNetwork.Response) -> T): T = throw java.net.UnknownHostException(url.host)
        override suspend fun refusal(url: Url): String? = null
    }

    /** Like the ICU crash: an Error, not an Exception, from deep inside the install. */
    private val crashing = object : ModelNetwork {
        override suspend fun <T> get(url: Url, headers: Map<String, String>, block: suspend (ModelNetwork.Response) -> T): T =
            throw ExceptionInInitializerError(IllegalArgumentException("U_REGEX_RULE_SYNTAX near index 12 in /data/app/x/base.apk"))
        override suspend fun refusal(url: Url): String? = null
    }

    private fun offer(sha256: String? = sha) = GgufOffer(
        name = "Tiny", fileName = "tiny-Q4_K_M.gguf",
        url = "https://huggingface.co/a/b/resolve/0123456789abcdef0123456789abcdef01234567/tiny-Q4_K_M.gguf",
        sizeBytes = gguf.size.toLong(), sha256 = sha256, source = "a/b@0123456", license = null,
    )

    /** A download left in downloads.json, as after a restart. */
    private fun pending(g: TestGraph, o: GgufOffer) {
        val dir = File(g.context.filesDir, "gguf-downloads").apply { mkdirs() }
        File(dir, "downloads.json").writeText(
            """[{"offer":{"name":"${o.name}","fileName":"${o.fileName}","url":"${o.url}","sizeBytes":${o.sizeBytes},"sha256":"${o.sha256}","source":"${o.source}"},"unmeteredOnly":true}]""",
        )
    }

    @Test
    fun anErrorDuringTheDownloadIsAFailureNotASpinner() = runBlocking {
        val g = graph(this)
        pending(g, offer())
        val downloads = GgufDownloads(g.context, crashing, g.ggufModels)
        val id = GgufDownloads.idFor(offer())
        assertEquals(DownloadOutcome.Failed, downloads.run(id) {})
        val failed = downloads.download(id)!!.state as GgufDownloadState.Failed
        assertTrue(failed.retryable)
        assertTrue(failed.message.contains("U_REGEX_RULE_SYNTAX"), failed.message)
        assertFalse(failed.message.contains("/data/app"), "paths are scrubbed")
    }

    @Test
    fun aJobThatEndsWhileTheRowSaysWorkingBecomesAFailure() = runBlocking {
        val g = graph(this)
        pending(g, offer())
        val downloads = GgufDownloads(g.context, offline, g.ggufModels)
        val id = GgufDownloads.idFor(offer())
        // After a restart with no job running, nothing shows as in progress.
        assertTrue(downloads.download(id)!!.state is GgufDownloadState.Paused)
        downloads.failed(id, IllegalStateException("x"))
        assertTrue(downloads.download(id)!!.state is GgufDownloadState.Failed)
        downloads.settleFinished(id, WorkInfo.State.FAILED) // already final: left as it is
        assertTrue(downloads.download(id)!!.state is GgufDownloadState.Failed)
    }

    @Test
    fun aDownloadOfAFileAlreadyHereSaysSo() = runBlocking {
        val g = graph(this)
        val installed = g.ggufModels.adopt(part(g, "a.part"), "tiny-Q4_K_M.gguf", "a/b@1234567", sha, verified = true)
        val downloads = GgufDownloads(g.context, offline, g.ggufModels)
        downloads.start(offer(), unmeteredOnly = true) // no job is enqueued: it returns before WorkManager
        val state = downloads.download(GgufDownloads.idFor(offer()))!!.state as GgufDownloadState.Installed
        assertEquals(installed.id, state.modelId)
        assertTrue(state.existing)
        assertEquals(listOf("tiny-q4_k_m.gguf"), ggufFiles(g))
    }

    @Test
    fun aPendingDownloadOfARecoveredFileIsDoneAtStart() = runBlocking {
        val g = graph(this)
        ggufDir(g).mkdirs()
        File(ggufDir(g), "tiny-q4_k_m.gguf").writeBytes(gguf)
        pending(g, offer())
        val models = GgufModels(g.context, g.onDeviceModels) // a fresh start
        val downloads = GgufDownloads(g.context, offline, models)
        val id = GgufDownloads.idFor(offer())
        val done = withTimeout(10_000) { downloads.downloads.first { list -> list.any { it.id == id && it.state is GgufDownloadState.Installed } } }
        assertTrue((done.single { it.id == id }.state as GgufDownloadState.Installed).existing)
        assertTrue(models.models.value.single().verified, "the verified download vouches for the recovered file")
        assertEquals(listOf("tiny-q4_k_m.gguf"), ggufFiles(g))
    }

    @Test
    fun reasonsAreScrubbed() {
        assertEquals("IllegalArgumentException: bad (path)", GgufErrorText.scrub(ExceptionInInitializerError(IllegalArgumentException("bad /data/user/0/dev.locus/files/x"))))
        assertEquals("IOException: see (address)", GgufErrorText.scrub(java.io.IOException("see https://cdn.example/sig?x=1")))
    }

    /** A server that answers every request with [status] and no body. */
    private fun answering(status: Int) = object : ModelNetwork {
        override suspend fun <T> get(url: Url, headers: Map<String, String>, block: suspend (ModelNetwork.Response) -> T): T =
            block(object : ModelNetwork.Response {
                override val status = status
                override fun header(name: String): String? = null
                override val body = java.io.ByteArrayInputStream(ByteArray(0))
            })
        override suspend fun refusal(url: Url): String? = null
    }

    @Test
    fun aLostConnectionWaitsAndRetriesByItselfThenFails() = runBlocking {
        val g = graph(this)
        pending(g, offer())
        val downloads = GgufDownloads(g.context, offline, g.ggufModels)
        val id = GgufDownloads.idFor(offer())
        repeat(DownloadRetry.MAX_ATTEMPTS - 1) {
            assertEquals(DownloadOutcome.RetryLater, downloads.run(id) {})
            assertTrue(downloads.download(id)!!.state is GgufDownloadState.Queued, "waiting for the retry, not failed")
        }
        assertEquals(DownloadOutcome.Failed, downloads.run(id) {})
        assertTrue((downloads.download(id)!!.state as GgufDownloadState.Failed).retryable, "the last attempt fails, with Retry")
        assertEquals(DownloadOutcome.RetryLater, downloads.run(id) {}, "a final failure starts the count again")
    }

    @Test
    fun aPauseNoticedAsADownloadErrorStillPauses() = runBlocking {
        val g = graph(this)
        pending(g, offer())
        // The body ends early just as the job is cancelled: the transfer reports "stopped early".
        val cutting = object : ModelNetwork {
            override suspend fun <T> get(url: Url, headers: Map<String, String>, block: suspend (ModelNetwork.Response) -> T): T {
                val job = currentCoroutineContext().job
                return block(object : ModelNetwork.Response {
                    override val status = 200
                    override fun header(name: String): String? = if (name == "Content-Length") "${gguf.size}" else null
                    override val body = object : java.io.InputStream() {
                        override fun read(): Int = -1
                        override fun read(b: ByteArray, off: Int, len: Int): Int = -1.also { job.cancel() }
                    }
                })
            }
            override suspend fun refusal(url: Url): String? = null
        }
        val downloads = GgufDownloads(g.context, cutting, g.ggufModels)
        val id = GgufDownloads.idFor(offer())
        var caught: Throwable? = null
        launch { try { downloads.run(id) {} } catch (e: Throwable) { caught = e; throw e } }.join()
        assertTrue(caught is CancellationException, "got $caught")
        assertTrue(downloads.download(id)!!.state is GgufDownloadState.Paused, "was ${downloads.download(id)!!.state}")
    }

    @Test
    fun aMissingFileFailsAtOnceAndAServerErrorRetries() = runBlocking {
        val g = graph(this)
        pending(g, offer())
        val id = GgufDownloads.idFor(offer())
        val gone = GgufDownloads(g.context, answering(404), g.ggufModels)
        assertEquals(DownloadOutcome.Failed, gone.run(id) {})
        assertFalse((gone.download(id)!!.state as GgufDownloadState.Failed).retryable)
        // Its own folder: nothing here depends on when the first instance's start-up work runs.
        val g2 = graph(this)
        pending(g2, offer())
        val busy = GgufDownloads(g2.context, answering(503), g2.ggufModels)
        assertEquals(DownloadOutcome.RetryLater, busy.run(id) {}, "row=${busy.download(id)}")
    }

    /**
     * Found as a flaky test: every instance rewrites downloads.json when it starts, and all of them
     * wrote through one temporary name, so one renamed the file over the index while another was still
     * writing into it. A reader then got an empty or spliced index and lost the row (and wrote that
     * loss back). Many instances over one folder at once must never lose it.
     */
    @Test
    fun instancesStartingTogetherNeverLoseTheIndex() = runBlocking {
        val id = GgufDownloads.idFor(offer())
        var lost = 0
        repeat(20) {
            val g = graph(this)
            pending(g, offer())
            val writers = (1..6).map { Thread { GgufDownloads(g.context, offline, g.ggufModels) } }
            writers.forEach(Thread::start)
            val end = System.nanoTime() + 20_000_000L
            while (System.nanoTime() < end) {
                if (GgufDownloads(g.context, offline, g.ggufModels).download(id) == null) lost++
            }
            writers.forEach(Thread::join)
        }
        assertEquals(0, lost, "instances that started with an empty list")
    }

    @Test
    fun aPauseThatSurfacesAsABrokenConnectionStaysPaused() = runBlocking {
        val g = graph(this)
        pending(g, offer())
        val cancelling = object : ModelNetwork {
            override suspend fun <T> get(url: Url, headers: Map<String, String>, block: suspend (ModelNetwork.Response) -> T): T {
                currentCoroutineContext().job.cancel() // what Pause does to the job; OkHttp then reports "Canceled"
                throw java.io.IOException("Canceled")
            }
            override suspend fun refusal(url: Url): String? = null
        }
        val downloads = GgufDownloads(g.context, cancelling, g.ggufModels)
        val id = GgufDownloads.idFor(offer())
        var caught: Throwable? = null
        launch { try { downloads.run(id) {} } catch (e: Throwable) { caught = e; throw e } }.join()
        assertTrue(caught is CancellationException, "got $caught")
        assertTrue(downloads.download(id)!!.state is GgufDownloadState.Paused)
    }

    @Test
    fun liteRtJobRetriesTransientFailuresThenFailsWithTheReason() = runBlocking {
        val g = graph(this)
        val id = OnDeviceCatalog.models.first().id
        val models = OnDeviceModels(g.context, offline)
        // What the worker returns, run after run: retry while transient failures are allowed, then failure.
        repeat(DownloadRetry.MAX_ATTEMPTS - 1) {
            assertEquals(ListenableWorker.Result.retry(), ModelDownloadWorker.job(models, id, wifiOnly = true) { _, _ -> })
            val waiting = models.states.value[id] as ModelState.Downloading
            assertTrue(waiting.wifiOnly, "the job's own network rule, not what the row said before")
        }
        assertEquals(ListenableWorker.Result.failure(), ModelDownloadWorker.job(models, id, wifiOnly = true) { _, _ -> })
        assertTrue((models.states.value[id] as ModelState.Failed).message.contains("No connection"))
        val gone = OnDeviceModels(g.context, answering(404))
        assertEquals(ListenableWorker.Result.failure(), ModelDownloadWorker.job(gone, id, wifiOnly = false) { _, _ -> })
        assertTrue((gone.states.value[id] as ModelState.Failed).message.contains("404"))
    }

    /** Android 12 and later refuse a foreground start from the background (ForegroundServiceStartNotAllowedException). */
    private fun refused(): Nothing = throw IllegalStateException("startForegroundService() not allowed due to mAllowStartForeground false")

    @Test
    fun aGgufDownloadGoesOnWhenAndroidRefusesTheForeground() = runBlocking {
        val g = graph(this)
        pending(g, offer())
        val sending = object : ModelNetwork {
            override suspend fun <T> get(url: Url, headers: Map<String, String>, block: suspend (ModelNetwork.Response) -> T): T = block(object : ModelNetwork.Response {
                override val status = 200
                override fun header(name: String): String? = null
                override val body = gguf.inputStream()
            })
            override suspend fun refusal(url: Url): String? = null
        }
        val downloads = GgufDownloads(g.context, sending, g.ggufModels)
        val id = GgufDownloads.idFor(offer())
        val asked = mutableListOf<GgufDownloadState.Running?>()
        val result = GgufDownloadWorker.job(downloads, id) { asked += it; refused() }
        assertEquals(ListenableWorker.Result.success(), result, "${downloads.download(id)?.state}")
        assertTrue(downloads.download(id)!!.state is GgufDownloadState.Installed)
        assertTrue(asked.first() == null && asked.any { it != null }, "asked again with the progress: $asked")
    }

    @Test
    fun aLiteRtDownloadGoesOnWhenAndroidRefusesTheForeground() = runBlocking {
        val g = graph(this)
        val id = OnDeviceCatalog.models.first().id
        val models = OnDeviceModels(g.context, offline)
        // It got as far as the network, which is down: tried again later, not failed for good.
        assertEquals(ListenableWorker.Result.retry(), ModelDownloadWorker.job(models, id, wifiOnly = true) { _, _ -> refused() })
        assertTrue(models.states.value[id] is ModelState.Downloading)
    }

    @Test
    fun aCancelWhileMovingToTheForegroundStaysACancel() = runBlocking {
        val g = graph(this)
        pending(g, offer())
        val downloads = GgufDownloads(g.context, offline, g.ggufModels)
        val caught = runCatching { GgufDownloadWorker.job(downloads, GgufDownloads.idFor(offer())) { throw CancellationException("stopped") } }.exceptionOrNull()
        assertTrue(caught is CancellationException, "got $caught")
    }

    @Test
    fun aLiteRtJobStoppedByAndroidDoesntUseUpItsRetries() = runBlocking {
        val g = graph(this)
        val id = OnDeviceCatalog.models.first().id
        val stopping = object : ModelNetwork {
            override suspend fun <T> get(url: Url, headers: Map<String, String>, block: suspend (ModelNetwork.Response) -> T): T {
                currentCoroutineContext().job.cancel() // Wi-Fi lost: WorkManager stops the job
                throw java.io.IOException("Canceled")
            }
            override suspend fun refusal(url: Url): String? = null
        }
        repeat(DownloadRetry.MAX_ATTEMPTS) {
            launch { OnDeviceModels(g.context, stopping).runDownload(id, wifiOnly = true) { _, _ -> } }.join()
        }
        val models = OnDeviceModels(g.context, offline)
        assertEquals(DownloadOutcome.RetryLater, models.runDownload(id, wifiOnly = true) { _, _ -> }, "stops aren't failures")
    }

    @Test
    fun anUnexpectedErrorEndsTheLiteRtRowInsteadOfLeavingItDownloading() = runBlocking {
        val g = graph(this)
        val id = OnDeviceCatalog.models.first().id
        val broken = object : ModelNetwork {
            override suspend fun <T> get(url: Url, headers: Map<String, String>, block: suspend (ModelNetwork.Response) -> T): T =
                throw SecurityException("Permission denied (missing INTERNET permission?)")
            override suspend fun refusal(url: Url): String? = null
        }
        val models = OnDeviceModels(g.context, broken)
        assertEquals(DownloadOutcome.Failed, models.runDownload(id, wifiOnly = false) { _, _ -> })
        assertTrue((models.states.value[id] as ModelState.Failed).message.contains("SecurityException"))
    }

    @Test
    fun aLiteRtModelCountsAsInstalledOnlyWithAMatchingMarker() = runBlocking {
        val g = graph(this)
        val m = OnDeviceCatalog.models.first()
        val dir = File(g.context.filesDir, "models").apply { mkdirs() }
        val file = File(dir, "${m.id}.litertlm")
        val marker = File(dir, "${m.id}.verified")
        try {
            java.io.RandomAccessFile(file, "rw").use { it.setLength(m.sizeBytes) } // sparse: the right size, no gigabytes written
            marker.writeText("stale")
            assertEquals(ModelState.NotDownloaded, OnDeviceModels(g.context, offline).states.value[m.id])
            marker.writeText(m.sha256)
            val models = OnDeviceModels(g.context, offline)
            assertTrue(models.isReady(m.id))
            file.delete()
            assertFalse(models.isReady(m.id), "a file that went away isn't loadable")
            assertEquals(ModelState.NotDownloaded, models.states.value[m.id])
        } finally {
            file.delete()
            marker.delete()
        }
    }
}
