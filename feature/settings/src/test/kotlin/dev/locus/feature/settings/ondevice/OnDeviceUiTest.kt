package dev.locus.feature.settings.ondevice

import dev.locus.core.model.SettingsDestination
import dev.locus.core.ondevice.DeviceMemory
import dev.locus.core.ondevice.MemoryGate
import dev.locus.core.ondevice.ModelState
import dev.locus.core.ondevice.OnDeviceCatalog
import dev.locus.core.ondevice.gguf.DownloadException
import dev.locus.core.ondevice.gguf.GgufCatalog
import dev.locus.core.ondevice.gguf.GgufDownloadState
import dev.locus.core.ondevice.gguf.GgufDownloadText
import dev.locus.core.ondevice.gguf.HfError
import dev.locus.feature.settings.SettingsPage
import dev.locus.feature.settings.settingsPageFor
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The on-device screens' decisions: routes, the fit verdict, filters, download states and spoken rows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OnDeviceUiTest {
    private val res: Resources get() = ApplicationProvider.getApplicationContext<Context>().resources

    private val gib = 1024L * 1024 * 1024
    private fun phone(gb: Long) = DeviceMemory(gb * gib, null, gb * gib / 2, false)

    @Test
    fun modelKeysSurviveTheRoute() {
        listOf(ModelKey.LiteRt("gemma-4-e2b"), ModelKey.Catalog("qwen3.5-2b"), ModelKey.Installed("gguf:qwen3.5-2b-q4_k_m"), ModelKey.Repo("unsloth/Qwen3.5-2B-GGUF")).forEach {
            assertEquals(it, ModelKey.parse(it.encode()))
        }
        assertNull(ModelKey.parse("nonsense"))
        assertNull(ModelKey.parse("repo:"))
        assertNull(ModelKey.parse("other:x"))
    }

    @Test
    fun linksToOnDeviceModelsOpenItsOwnScreen() {
        assertEquals(SettingsDestination.OnDeviceModels, SettingsDestination.inText("Import one in Settings → Models and network → On-device models."))
        assertEquals(SettingsDestination.Models, SettingsDestination.inText("Add a key in Settings → Models and network."))
        // As Settings names the page since the new look.
        assertEquals(SettingsDestination.OnDeviceModels, SettingsDestination.inText("Try it in Settings → Models and network → On-device models."))
        assertEquals(SettingsDestination.Models, SettingsDestination.inText("Turn it on in Settings → Models and network."))
        assertEquals(SettingsDestination.Storage, SettingsDestination.inText("Settings → About and privacy → Diagnostics → Storage shows it."))
        // A Settings route naming it (not routed by the app) still lands on its parent page.
        assertEquals(SettingsPage.Models, settingsPageFor(SettingsDestination.OnDeviceModels))
    }

    @Test
    fun theFitVerdictFollowsTheMemoryRules() {
        assertEquals(Fit.Fits, ggufFit(2 * gib, phone(8)))
        assertEquals(Fit.Tight, ggufFit(6 * gib, phone(8))) // above 65 %
        assertEquals(Fit.TooLarge, ggufFit(9 * gib, phone(8)))
        assertEquals(Fit.Unknown, ggufFit(2 * gib, DeviceMemory(0, null, 0, false)))
        assertEquals(Fit.Unknown, ggufFit(null, phone(8)))
        val e4b = OnDeviceCatalog.models.first { it.minRamGb == 12 }
        assertEquals(Fit.Tight, liteRtFit(MemoryGate.check(e4b.minRamGb, phone(8)), phone(8)), "below the minimum warns, never refuses")
        assertEquals(Fit.Fits, liteRtFit(MemoryGate.check(e4b.minRamGb, phone(16)), phone(16)))
    }

    private fun items(memory: DeviceMemory) =
        OnDeviceCatalog.models.map { DiscoverItem.of(it, MemoryGate.check(it.minRamGb, memory), memory) } + GgufCatalog.models.map { DiscoverItem.of(it, memory) }

    @Test
    fun discoverFiltersCombine() {
        val all = items(phone(4))
        val fits = DiscoverFilters().apply(all)
        assertTrue(fits.isNotEmpty() && fits.all { it.fit == Fit.Fits }, "fits this phone is on by default")
        assertTrue(fits.size < all.size, "a 4 GB phone doesn't fit everything")
        val small = DiscoverFilters(fitsOnly = false, smallOnly = true).apply(all)
        assertTrue(small.isNotEmpty() && small.all { it.sizeBytes < 1_000_000_000 })
        val liteRt = DiscoverFilters(fitsOnly = false, engine = Engine.LiteRt).apply(all)
        assertEquals(OnDeviceCatalog.models.size, liteRt.size)
        assertTrue(DiscoverFilters(fitsOnly = false, toolsOnly = true).apply(all).all { it.tools })
        assertTrue(DiscoverFilters(engine = Engine.LiteRt, smallOnly = true).apply(all).isEmpty())
    }

    @Test
    fun aMomentOfLowMemoryDoesNotEmptyTheFitsFilter() {
        val steady = items(phone(8))
        // Android's low-memory flag is a moment's state (a camera was just in front): the rows warn, the list stays.
        val dip = items(phone(8).copy(lowMemory = true))
        assertTrue(dip.any { it.fit == Fit.Tight }, "the rows still show the moment's warning")
        assertEquals(DiscoverFilters().apply(steady).map { it.key }, DiscoverFilters().apply(dip).map { it.key })
        assertTrue(DiscoverFilters().apply(dip).isNotEmpty())
        assertEquals(topPicks(steady).map { it.key }, topPicks(dip).map { it.key })
    }

    @Test
    fun topPicksSpreadAcrossSizesThatFit() {
        val picks = topPicks(items(phone(8)))
        assertEquals(3, picks.size)
        assertTrue(picks.all { it.fit == Fit.Fits && it.tools })
        assertEquals(picks.sortedBy { it.sizeBytes }, picks)
    }

    @Test
    fun downloadStatesMapForBothEngines() {
        assertEquals(DownloadUi.Waiting(0, 100, wifiOnly = true), GgufDownloadState.Queued(0, 100, wifiOnly = true).toUi())
        val running = GgufDownloadState.Running(50, 100, 10, 5).toUi() as DownloadUi.Running
        assertEquals(0.5f, running.fraction)
        assertEquals(DownloadUi.Paused(30, 100), GgufDownloadState.Paused(30, 100).toUi())
        assertEquals(DownloadUi.Failed(0, 100, "x", false), GgufDownloadState.Failed("x", 0, 100, false).toUi())
        assertEquals(DownloadUi.Done("gguf:m", "ab", true), GgufDownloadState.Installed("gguf:m", "ab", true).toUi())

        assertEquals(DownloadUi.Waiting(0, 10, true), liteRtDownloadUi(ModelState.Downloading(0, 10, wifiOnly = true), 0, 10))
        assertTrue(liteRtDownloadUi(ModelState.Downloading(5, 10), 0, 10) is DownloadUi.Running)
        assertEquals(DownloadUi.Paused(4, 10), liteRtDownloadUi(ModelState.NotDownloaded, 4, 10))
        assertNull(liteRtDownloadUi(ModelState.NotDownloaded, 0, 10))
        assertNull(liteRtDownloadUi(ModelState.Ready, 0, 10))
        assertTrue(liteRtDownloadUi(ModelState.Failed("broke"), 0, 10) is DownloadUi.Failed)

        assertEquals("2.6\u00A0GB\nWaiting for Wi-Fi", statusLines(res, DownloadUi.Waiting(0, 2_588_147_712, wifiOnly = true)))
        assertEquals("Waiting to start", statusLines(res, DownloadUi.Waiting(0, null, wifiOnly = false)))
        assertTrue(statusLines(res, DownloadUi.Paused(30, 100)).endsWith("\nPaused"))
        assertEquals("1.3\u00A0GB", gb(1_280_835_840, java.util.Locale.US))
        assertEquals("1,3\u00A0GB", gb(1_280_835_840, java.util.Locale.forLanguageTag("pt-BR")))
    }

    @Test
    fun downloadProgressIsInTheAppsLanguage() {
        val nb = "\u00A0"
        val running = DownloadUi.Running(800_000_000, 1_915_305_312, 4_200_000, 190)
        // English: exactly the words Settings wrote before (GgufDownloadText's English forms).
        assertEquals("0.8$nb/${nb}1.9${nb}GB\n4.2${nb}MB/s \u00B7 4${nb}min${nb}left", statusLines(res, running))
        assertEquals(
            listOfNotNull(GgufDownloadText.amount(800_000_000, 1_915_305_312), GgufDownloadText.rate(4_200_000, 190)).joinToString("\n"),
            statusLines(res, running),
        )
        assertEquals("0.8$nb/${nb}1.9${nb}GB\nPaused", statusLines(res, DownloadUi.Paused(800_000_000, 1_915_305_312)))
        val spanish = ApplicationProvider.getApplicationContext<Context>().let { c ->
            val config = android.content.res.Configuration(c.resources.configuration).apply { setLocale(java.util.Locale.forLanguageTag("es")) }
            c.createConfigurationContext(config).resources
        }
        assertEquals("0,8$nb/${nb}1,9${nb}GB\n4,2${nb}MB/s \u00B7 quedan 4${nb}min", statusLines(spanish, running))
    }

    /** Found on a phone: a Wi-Fi-only LiteRT download said "Waiting for Wi-Fi" while bytes arrived, and showed no speed. */
    @Test
    fun aLiteRtRowWaitsOnlyWhileNoBytesArrive() {
        val nb = "\u00A0"
        val size = 1_915_305_312L
        val running = liteRtDownloadUi(ModelState.Downloading(800_000_000, size, bytesPerSecond = 4_200_000, etaSeconds = 190), 0, size)
        assertEquals(DownloadUi.Running(800_000_000, size, 4_200_000, 190), running)
        assertEquals("0.8$nb/${nb}1.9${nb}GB\n4.2${nb}MB/s \u00B7 4${nb}min${nb}left", statusLines(res, running!!))
        assertEquals(DownloadUi.Waiting(5, 10, wifiOnly = false), liteRtDownloadUi(ModelState.Downloading(5, 10, waiting = true), 0, 10))
        assertEquals(DownloadUi.Waiting(5, 10, wifiOnly = true), liteRtDownloadUi(ModelState.Downloading(5, 10, wifiOnly = true, waiting = true), 0, 10))
    }

    @Test
    fun aDownloadStoppedPartWayWaitsForAConnection() {
        val nb = "\u00A0"
        val stopped = DownloadUi.Waiting(800_000_000, 1_915_305_312, wifiOnly = false)
        assertEquals("0.8$nb/${nb}1.9${nb}GB\nWaiting for a connection", statusLines(res, stopped))
        assertEquals("Gemma 4 E2B waiting for a connection", stopped.announcement(res, "Gemma 4 E2B"))
        // Nothing downloaded yet, or waiting for Wi-Fi: as before.
        assertEquals("Waiting to start", statusLines(res, DownloadUi.Waiting(0, null, wifiOnly = false)))
        assertEquals("Gemma 4 E2B waiting", DownloadUi.Waiting(0, 10, wifiOnly = false).announcement(res, "Gemma 4 E2B"))
        assertEquals("0.8$nb/${nb}1.9${nb}GB\nWaiting for Wi-Fi", statusLines(res, stopped.copy(wifiOnly = true)))
        assertEquals("Gemma 4 E2B waiting for Wi-Fi", stopped.copy(wifiOnly = true).announcement(res, "Gemma 4 E2B"))
        val spanish = ApplicationProvider.getApplicationContext<Context>().let { c ->
            val config = android.content.res.Configuration(c.resources.configuration).apply { setLocale(java.util.Locale.forLanguageTag("es")) }
            c.createConfigurationContext(config).resources
        }
        assertEquals("0,8$nb/${nb}1,9${nb}GB\nEsperando conexión", statusLines(spanish, stopped))
    }

    @Test
    fun aRowIsReadAsOneItem() {
        assertEquals("Qwen3.5 2B, 1.3 GB, fits this phone, supports tools, Get", spokenRow(res, "Qwen3.5 2B", 1_280_835_840, Fit.Fits, true, "Get"))
        assertEquals("SmolLM2, chat only", spokenRow(res, "SmolLM2", null, null, false, null))
        assertEquals("Qwen3.5 2B, too large for this phone", spokenRow(res, "Qwen3.5 2B", null, Fit.TooLarge, null, null))
    }

    @Test
    fun progressIsAnnouncedInTenPercentSteps() {
        assertEquals(40, announceStep(0.43f))
        assertEquals(100, announceStep(1f))
        assertNull(announceStep(null))
    }

    @Test
    fun pastedUrlsAreCheckedAsTyped() {
        assertNull(urlWarning(""))
        assertNull(urlWarning("https://huggingface.co/a/b/resolve/main/x.gguf"))
        assertTrue(res.getString(urlWarning("http://example.com/x.gguf")!!).contains("https"))
        assertTrue(urlWarning("example.com/x.gguf") != null)
    }

    @Test
    fun problemsSayWhatToDo() {
        assertEquals(Problem.Kind.Gated, Problem.of(HfError.Gated("meta-llama/x")).kind)
        assertTrue(res.getString(Problem.of(HfError.Gated("meta-llama/x")).adviceRes!!).contains("import"))
        assertEquals("Needs a Hugging Face login", res.getString(Problem.of(HfError.Gated("meta-llama/x")).titleRes!!))
        assertEquals("Something went wrong: boom", Problem.of(IllegalStateException("boom")).message.asString(res))
        assertEquals("Qwen3.5 0.8B is already on this phone", Finished("Qwen3.5 0.8B", "gguf:m", existing = true, verified = true).message.asString(res))
        assertEquals("Qwen3.5 0.8B installed and verified", Finished("Qwen3.5 0.8B", "gguf:m", existing = false, verified = true).message.asString(res))
        assertEquals(Problem.Kind.RateLimited, Problem.of(HfError.RateLimited(30)).kind)
        assertEquals(Problem.Kind.Offline, Problem.of(HfError.Offline("No connection")).kind)
        assertEquals(Problem.Kind.Offline, Problem.of(DownloadException("No connection to huggingface.co.")).kind)
        assertEquals(Problem.Kind.Other, Problem.of(DownloadException("Blocked: 192.168.1.1", retryable = false)).kind)
    }
}
