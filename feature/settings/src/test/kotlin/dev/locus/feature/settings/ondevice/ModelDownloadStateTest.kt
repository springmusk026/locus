package dev.locus.feature.settings.ondevice

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import dev.locus.core.ondevice.DownloadOutcome
import dev.locus.core.ondevice.ModelJobs
import dev.locus.core.ondevice.ModelState
import dev.locus.core.ondevice.OnDeviceCatalog
import dev.locus.core.ondevice.OnDeviceModels
import dev.locus.core.ondevice.PendingJob
import dev.locus.core.ondevice.gguf.GgufDownloadState
import dev.locus.core.ondevice.gguf.GgufDownloads
import dev.locus.core.ondevice.gguf.GgufOffer
import dev.locus.core.ondevice.gguf.GgufTransfer
import dev.locus.core.ondevice.gguf.ModelNetwork
import dev.locus.core.testing.TestGraph
import io.ktor.http.Url
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Found on a phone downloading Gemma 4 E2B: the row said "Waiting for Wi-Fi" while bytes arrived,
 * and when Android stopped the job (Wi-Fi lost) it said "Paused" although WorkManager carried the
 * download on by itself. A row waits only while no bytes arrive, a stop by Android waits again from
 * the partial file, and only the user's Pause or Cancel pauses it.
 */
class ModelDownloadStateTest {

    /** WorkManager in memory: [held] is the jobs it still holds, by work name, also after a cancel (a read racing it); [cancel] stops the running job. */
    private class FakeJobs(context: android.content.Context) : ModelJobs(context) {
        val held = ConcurrentHashMap<String, PendingJob>()
        val asked = CopyOnWriteArrayList<String>()
        val cancelled = CopyOnWriteArrayList<String>()
        @Volatile var running: Job? = null
        /** Runs once during the next [pending], after it found the job. */
        @Volatile var duringRead: (() -> Unit)? = null

        override fun enqueue(workName: String, request: OneTimeWorkRequest, policy: ExistingWorkPolicy) = Unit
        override fun cancel(workName: String) {
            cancelled += workName
            running?.cancel()
        }
        override fun pending(workName: String): PendingJob? = held[workName].also {
            asked += workName
            duringRead?.let { duringRead = null; it() }
        }
    }

    /**
     * A server for a file of [size] bytes: each request gets [chunks] MiB (a 206 from a Range, else a
     * 200 with no Content-Length), then [afterChunks] runs once on the next read and the body ends. Records each Range and the partial file's length when it was asked.
     */
    private class Server(private val size: Long, private val part: () -> File, private val jobs: FakeJobs) : ModelNetwork {
        val ranges = CopyOnWriteArrayList<String?>()
        val partAtRequest = CopyOnWriteArrayList<Long>()
        var chunks = 2
        var afterChunks: () -> Unit = {}
        /** Keep returning bytes after [afterChunks] (so the transfer notices a cancel itself) instead of ending the body. */
        var keepSending = false

        override suspend fun <T> get(url: Url, headers: Map<String, String>, block: suspend (ModelNetwork.Response) -> T): T {
            jobs.running = currentCoroutineContext().job
            val range = headers["Range"]
            ranges += range
            partAtRequest += part().takeIf { it.isFile }?.length() ?: 0
            val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toLong() ?: 0
            var sent = 0L
            var fired = false
            return block(object : ModelNetwork.Response {
                override val status = if (range != null) 206 else 200
                override fun header(name: String): String? = when (name) {
                    "Content-Range" -> if (range != null) "bytes $from-${size - 1}/$size" else null
                    else -> null
                }
                override val body = object : InputStream() {
                    override fun read(): Int = -1
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val end = chunks.toLong() * CHUNK
                        if (sent >= end && !fired) {
                            fired = true
                            afterChunks()
                        }
                        if (sent >= end && !keepSending) return -1
                        val n = minOf(len.toLong(), CHUNK - sent % CHUNK).toInt()
                        b.fill(1, off, off + n)
                        sent += n
                        return n
                    }
                }
            })
        }

        override suspend fun refusal(url: Url): String? = null
    }

    private fun graph() = TestGraph(CoroutineScope(SupervisorJob() + Dispatchers.Default))

    private val model = OnDeviceCatalog.models.first() // Gemma 4 E2B, 2.5 GB
    private val liteRtWork = "model-download-${model.id}"

    private fun liteRtPart(g: TestGraph) = File(File(g.context.filesDir, "models").apply { mkdirs() }, "${model.id}.part")

    /** The transfer checks there's room for the whole model before it writes a byte. */
    private fun assumeRoomFor(bytes: Long, g: TestGraph) =
        assumeTrue("needs ${bytes / 1_000_000} MB free", g.context.filesDir.usableSpace > bytes + GgufTransfer.STORAGE_MARGIN)

    /** Waits until the start-up check asked about every name in [names], so it can't race the test. */
    private suspend fun FakeJobs.awaitStartup(vararg names: String) = withTimeout(10_000) {
        while (!names.all { it in asked }) delay(5)
    }

    private suspend fun liteRt(g: TestGraph, network: ModelNetwork, jobs: FakeJobs): OnDeviceModels =
        OnDeviceModels(g.context, network, jobs).also { jobs.awaitStartup(*OnDeviceCatalog.models.map { "model-download-${it.id}" }.toTypedArray()) }

    @Test
    fun aWifiOnlyLiteRtDownloadIsntWaitingWhileBytesArrive() = runBlocking {
        val g = graph()
        assumeRoomFor(model.sizeBytes, g)
        val jobs = FakeJobs(g.context)
        val server = Server(model.sizeBytes, { liteRtPart(g) }, jobs).apply { chunks = 3 }
        val models = liteRt(g, server, jobs)
        jobs.held[liteRtWork] = PendingJob(unmeteredOnly = true)
        val seen = mutableListOf<ModelState?>()
        // The body ends after a few MB of the 2.5 GB: "stopped early", a transient failure.
        assertEquals(DownloadOutcome.RetryLater, models.runDownload(model.id, wifiOnly = true) { _, _ -> seen += models.states.value[model.id] })
        assertTrue(seen.isNotEmpty())
        seen.forEach { s ->
            val d = s as ModelState.Downloading
            assertFalse(d.waiting, "bytes are arriving: $d")
            assertFalse(d.wifiOnly, "only a waiting row waits for Wi-Fi: $d")
            assertTrue(liteRtDownloadUi(d, 0, model.sizeBytes) is DownloadUi.Running, "$d")
        }
        assertEquals(ModelState.Downloading(3L * CHUNK, model.sizeBytes, wifiOnly = true, waiting = true), models.states.value[model.id])
        assertEquals(3L * CHUNK, liteRtPart(g).length())
    }

    @Test
    fun aLiteRtJobStoppedByAndroidWaitsAndResumesWhereItWas() = runBlocking {
        // Both ways a stop reaches the run: as the cancel itself, or first as a body that ended early.
        for (keepSending in listOf(true, false)) {
            val g = graph()
            assumeRoomFor(model.sizeBytes, g)
            val jobs = FakeJobs(g.context)
            val server = Server(model.sizeBytes, { liteRtPart(g) }, jobs)
            val models = liteRt(g, server, jobs)
            jobs.held[liteRtWork] = PendingJob(unmeteredOnly = true)
            // Wi-Fi lost: WorkManager stops the worker and keeps the job.
            server.keepSending = keepSending
            server.afterChunks = { jobs.running?.cancel() }
            launch { models.runDownload(model.id, wifiOnly = true) { _, _ -> } }.join()
            val have = liteRtPart(g).length()
            assertTrue(have >= 2L * CHUNK, "kept $have")
            val waiting = models.states.value[model.id] as ModelState.Downloading
            assertEquals(ModelState.Downloading(have, model.sizeBytes, wifiOnly = true, waiting = true), waiting, "keepSending=$keepSending")
            assertEquals(DownloadUi.Waiting(have, model.sizeBytes, wifiOnly = true), liteRtDownloadUi(waiting, have, model.sizeBytes))

            // WorkManager runs it again: it resumes from the partial file, never from the start.
            server.keepSending = false
            server.afterChunks = {}
            models.runDownload(model.id, wifiOnly = true) { _, _ -> }
            assertEquals("bytes=$have-", server.ranges[1])
            assertEquals(have, server.partAtRequest[1])
            assertEquals(have + 2L * CHUNK, liteRtPart(g).length(), "appended, not truncated")
        }
    }

    @Test
    fun aLiteRtDownloadTheUserStoppedStaysStopped() = runBlocking {
        val g = graph()
        assumeRoomFor(model.sizeBytes, g)
        val jobs = FakeJobs(g.context)
        val server = Server(model.sizeBytes, { liteRtPart(g) }, jobs).apply { keepSending = true }
        val models = liteRt(g, server, jobs)
        // A read racing the cancel still finds the job unfinished.
        jobs.held[liteRtWork] = PendingJob(unmeteredOnly = true)
        server.afterChunks = { models.cancel(model.id) }
        launch { models.runDownload(model.id, wifiOnly = true) { _, _ -> } }.join()
        assertEquals(listOf(liteRtWork), jobs.cancelled)
        assertEquals(ModelState.NotDownloaded, models.states.value[model.id])
        val kept = models.partialBytes(model.id)
        assertTrue(kept >= 2L * CHUNK, "the partial file is kept: $kept")
        assertEquals(DownloadUi.Paused(kept, model.sizeBytes), liteRtDownloadUi(ModelState.NotDownloaded, kept, model.sizeBytes))
    }

    /** Android stops the run, and the user's Pause lands while the run reads WorkManager: the Pause wins. */
    @Test
    fun aPauseDuringAStopByAndroidIsntWrittenOver() = runBlocking {
        val g = graph()
        assumeRoomFor(model.sizeBytes, g)
        val jobs = FakeJobs(g.context)
        val server = Server(model.sizeBytes, { liteRtPart(g) }, jobs).apply { keepSending = true }
        val models = liteRt(g, server, jobs)
        jobs.held[liteRtWork] = PendingJob(unmeteredOnly = true)
        server.afterChunks = {
            jobs.duringRead = { models.cancel(model.id) }
            jobs.running?.cancel()
        }
        launch { models.runDownload(model.id, wifiOnly = true) { _, _ -> } }.join()
        assertEquals(ModelState.NotDownloaded, models.states.value[model.id])

        val g2 = graph()
        val jobs2 = FakeJobs(g2.context)
        val server2 = Server(ggufSize, { ggufPart(g2) }, jobs2).apply { keepSending = true }
        val downloads = gguf(g2, server2, jobs2)
        jobs2.held[ggufWork] = PendingJob(unmeteredOnly = true)
        server2.afterChunks = {
            jobs2.duringRead = { downloads.pause(ggufId) }
            jobs2.running?.cancel()
        }
        launch { downloads.run(ggufId) {} }.join()
        assertTrue(downloads.download(ggufId)!!.state is GgufDownloadState.Paused, "was ${downloads.download(ggufId)!!.state}")
    }

    @Test
    fun afterARestartAJobWorkManagerHoldsShowsWaiting() = runBlocking {
        val g = graph()
        liteRtPart(g).writeBytes(ByteArray(1234))
        val other = OnDeviceCatalog.models[1]
        val jobs = FakeJobs(g.context).apply { held[liteRtWork] = PendingJob(unmeteredOnly = true) }
        val models = OnDeviceModels(g.context, g.modelNetwork, jobs)
        val states = withTimeout(10_000) { models.states.first { it[model.id] != ModelState.NotDownloaded } }
        assertEquals(ModelState.Downloading(1234, model.sizeBytes, wifiOnly = true, waiting = true), states[model.id])

        // No job held: not downloaded, as before. The other model's job, checked after it, any network.
        val g2 = graph()
        val jobs2 = FakeJobs(g2.context).apply { held["model-download-${other.id}"] = PendingJob(unmeteredOnly = false) }
        val fresh = OnDeviceModels(g2.context, g2.modelNetwork, jobs2)
        val after = withTimeout(10_000) { fresh.states.first { it[other.id] != ModelState.NotDownloaded } }
        assertEquals(ModelState.Downloading(0, other.sizeBytes, wifiOnly = false, waiting = true), after[other.id])
        assertEquals(ModelState.NotDownloaded, after[model.id])
    }

    private val ggufSize = 8L * CHUNK

    private fun offer() = GgufOffer(
        name = "Tiny", fileName = "tiny-Q4_K_M.gguf",
        url = "https://huggingface.co/a/b/resolve/0123456789abcdef0123456789abcdef01234567/tiny-Q4_K_M.gguf",
        sizeBytes = ggufSize, sha256 = null, source = "a/b@0123456", license = null,
    )

    private val ggufId = GgufDownloads.idFor(offer())
    private val ggufWork = "gguf-download-$ggufId"

    private fun ggufPart(g: TestGraph) = File(File(g.context.filesDir, "gguf-downloads"), "$ggufId.part")

    /** A download left in downloads.json, as after a restart, then the downloads with [jobs] once their start-up check ran. */
    private suspend fun gguf(g: TestGraph, network: ModelNetwork, jobs: FakeJobs): GgufDownloads {
        val o = offer()
        File(g.context.filesDir, "gguf-downloads").apply { mkdirs() }.resolve("downloads.json").writeText(
            """[{"offer":{"name":"${o.name}","fileName":"${o.fileName}","url":"${o.url}","sizeBytes":${o.sizeBytes},"source":"${o.source}"},"unmeteredOnly":true}]""",
        )
        return GgufDownloads(g.context, network, g.ggufModels, jobs).also { jobs.awaitStartup(ggufWork) }
    }

    @Test
    fun aGgufJobStoppedByAndroidIsQueuedAndResumesWhereItWas() = runBlocking {
        val g = graph()
        val jobs = FakeJobs(g.context)
        val server = Server(ggufSize, { ggufPart(g) }, jobs).apply { keepSending = true }
        val downloads = gguf(g, server, jobs)
        jobs.held[ggufWork] = PendingJob(unmeteredOnly = true)
        server.afterChunks = { jobs.running?.cancel() }
        launch { downloads.run(ggufId) {} }.join()
        val have = ggufPart(g).length()
        assertTrue(have >= 2L * CHUNK, "kept $have")
        assertEquals(GgufDownloadState.Queued(have, ggufSize, wifiOnly = true), downloads.download(ggufId)!!.state)

        server.keepSending = false
        server.afterChunks = {}
        downloads.run(ggufId) {}
        assertEquals("bytes=$have-", server.ranges[1])
        assertEquals(have, server.partAtRequest[1])
        assertEquals(have + 2L * CHUNK, ggufPart(g).length(), "appended, not truncated")
    }

    @Test
    fun aGgufDownloadTheUserPausedStaysPaused() = runBlocking {
        val g = graph()
        val jobs = FakeJobs(g.context)
        val server = Server(ggufSize, { ggufPart(g) }, jobs).apply { keepSending = true }
        val downloads = gguf(g, server, jobs)
        jobs.held[ggufWork] = PendingJob(unmeteredOnly = true)
        server.afterChunks = { downloads.pause(ggufId) }
        launch { downloads.run(ggufId) {} }.join()
        assertEquals(listOf(ggufWork), jobs.cancelled)
        val have = ggufPart(g).length()
        assertEquals(GgufDownloadState.Paused(have, ggufSize), downloads.download(ggufId)!!.state)
        assertTrue(have >= 2L * CHUNK)
    }

    @Test
    fun aGgufRunIsntWaitingWhileItConnects() = runBlocking {
        val g = graph()
        val jobs = FakeJobs(g.context)
        var atRequest: GgufDownloadState? = null
        lateinit var downloads: GgufDownloads
        val server = object : ModelNetwork {
            override suspend fun <T> get(url: Url, headers: Map<String, String>, block: suspend (ModelNetwork.Response) -> T): T {
                atRequest = downloads.download(ggufId)?.state
                throw java.net.UnknownHostException(url.host)
            }
            override suspend fun refusal(url: Url): String? = null
        }
        downloads = gguf(g, server, jobs)
        downloads.run(ggufId) {}
        assertEquals(GgufDownloadState.Running(0, ggufSize, null, null), atRequest)
    }

    private companion object {
        const val CHUNK = 1 shl 20
    }
}
