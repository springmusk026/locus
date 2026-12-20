package dev.locus.feature.settings.ondevice

import dev.locus.core.ondevice.DeviceMemory
import dev.locus.core.ondevice.EngineStatus
import dev.locus.core.ondevice.ModelState
import dev.locus.core.ondevice.OnDeviceCatalog
import dev.locus.core.ondevice.gguf.GgufCatalog
import dev.locus.core.ondevice.gguf.GgufDownload
import dev.locus.core.ondevice.gguf.GgufDownloadState
import dev.locus.core.ondevice.gguf.GgufMemory
import dev.locus.core.ondevice.gguf.GgufModel
import dev.locus.core.ondevice.gguf.GgufOffer
import dev.locus.core.ondevice.gguf.HfFile
import dev.locus.core.ondevice.gguf.HfFileKind
import dev.locus.core.ondevice.Accelerator
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import dev.locus.core.designsystem.UiText
import dev.locus.feature.settings.R

/** The library's and the detail's view of the managers' states (OnDeviceLibraryViewModel.library, OnDeviceDetailViewModel.recommend). */
class OnDeviceViewModelsTest {
    private val gib = 1024L * 1024 * 1024
    private val phone = DeviceMemory(8 * gib, null, 4 * gib, false)
    private val qwen = GgufCatalog.models.first { it.id == "qwen3.5-2b" }
    private val small = GgufCatalog.models.first { it.id == "qwen3.5-0.8b" }

    private fun model(id: String, sha: String?, size: Long = 500_000_000) = GgufModel(
        id = id, name = id, fileName = "$id.gguf", architecture = "qwen35", quant = "Q4_K_M", sizeLabel = "0.8B", license = "apache-2.0",
        sizeBytes = size, trainedContext = 32_768, contextTokens = 16_384, kvBytesPerToken = 49_152, tools = true, hasTemplate = true,
        importedAt = 0, sha256 = sha, verified = sha != null,
    )

    private fun offer(catalogId: String?, sha: String?) = GgufOffer(
        name = "Download", fileName = "x.gguf", url = "https://huggingface.co/a/b/resolve/0123456789abcdef0123456789abcdef01234567/x.gguf",
        sizeBytes = 1000, sha256 = sha, source = "a/b@0123456", license = null, catalogId = catalogId,
    )

    private fun library(
        states: Map<String, ModelState> = emptyMap(),
        partial: Map<String, Long> = emptyMap(),
        engine: EngineStatus = EngineStatus(),
        gguf: List<GgufModel> = emptyList(),
        downloads: List<GgufDownload> = emptyList(),
        filters: DiscoverFilters = DiscoverFilters(),
        default: String? = null,
    ) = OnDeviceLibraryViewModel.library(OnDeviceCatalog.models, states, partial, engine, gguf, downloads, phone, filters, default)

    @Test
    fun anEmptyPhoneShowsPicksAndEveryModelInDiscover() {
        val s = library()
        assertTrue(s.empty)
        assertTrue(s.installed.isEmpty() && s.downloads.isEmpty())
        assertEquals(OnDeviceCatalog.models.size + GgufCatalog.models.size, s.discoverAll.size)
        assertEquals(3, s.picks.size)
    }

    @Test
    fun installedModelsOfBothEnginesAreOneList() {
        val liteRt = OnDeviceCatalog.models.first()
        val installed = model("gguf:small", small.sha256)
        val s = library(
            states = mapOf(liteRt.id to ModelState.Ready),
            engine = EngineStatus(modelId = installed.id, backend = Accelerator.CPU),
            gguf = listOf(installed),
            default = installed.id,
        )
        assertEquals(listOf(Engine.LiteRt, Engine.LlamaCpp), s.installed.map { it.engine })
        assertEquals(UiText.Res(R.string.settings_ondevice_state_loaded), s.installed.last().state)
        assertTrue(s.installed.last().inUse)
        assertEquals(UiText.Res(R.string.settings_ondevice_state_idle), s.installed.first().state)
        // Installed models leave Discover: the LiteRT one, and the catalogue file with the same checksum.
        assertFalse(s.discoverAll.any { it.key == ModelKey.LiteRt(liteRt.id) || it.key == ModelKey.Catalog(small.id) })
        assertFalse(s.empty)
    }

    @Test
    fun downloadsArePinnedAndLeaveDiscover() {
        val liteRt = OnDeviceCatalog.models.first()
        val s = library(
            states = mapOf(liteRt.id to ModelState.Downloading(100, liteRt.sizeBytes)),
            downloads = listOf(
                GgufDownload("q", offer(qwen.id, qwen.sha256), unmeteredOnly = true, state = GgufDownloadState.Failed("No connection", 10, 1000, retryable = true)),
                GgufDownload("u", offer(null, null), unmeteredOnly = true, state = GgufDownloadState.Paused(10, null)),
            ),
        )
        assertEquals(3, s.downloads.size)
        assertTrue(s.downloads[0].ui is DownloadUi.Running)
        assertTrue(s.downloads[1].ui is DownloadUi.Failed)
        assertEquals(ModelKey.Catalog(qwen.id), s.downloads[1].key)
        assertEquals(null, s.downloads[2].key, "a URL download has no detail until it's installed")
        assertFalse(s.downloads[2].verified)
        assertFalse(s.discoverAll.any { it.key == ModelKey.Catalog(qwen.id) || it.key == ModelKey.LiteRt(liteRt.id) })
    }

    @Test
    fun aFinishedDownloadIsAMessageNotARow() {
        val done = GgufDownload("d", offer(null, "ab"), unmeteredOnly = true, state = GgufDownloadState.Installed("gguf:m", "ab", true, existing = true))
        assertTrue(library(gguf = listOf(model("gguf:m", "ab")), downloads = listOf(done)).downloads.isEmpty(), "Downloads lists only what's still to finish")
        assertEquals(UiText.Res(R.string.settings_ondevice_finished_existing, "Qwen3.5 0.8B"), Finished("Qwen3.5 0.8B", "gguf:m", existing = true, verified = true).message)
        assertEquals(UiText.Res(R.string.settings_ondevice_finished_verified, "Qwen3.5 0.8B"), Finished("Qwen3.5 0.8B", "gguf:m", existing = false, verified = true).message)
    }

    @Test
    fun filtersApplyToDiscoverOnly() {
        val s = library(filters = DiscoverFilters(fitsOnly = false, engine = Engine.LiteRt))
        assertEquals(OnDeviceCatalog.models.size, s.discover.size)
        assertEquals(OnDeviceCatalog.models.size + GgufCatalog.models.size, s.discoverAll.size)
    }

    @Test
    fun theDetailPreselectsQ4KMWhenItFits() {
        fun file(name: String, size: Long, kind: HfFileKind = HfFileKind.Model) = HfFile(name, size, "a".repeat(64), kind)
        val files = listOf(
            file("m-Q8_0.gguf", 2_000_000_000),
            file("m-Q4_K_M.gguf", 1_200_000_000),
            file("m-Q2_K.gguf", 700_000_000),
            file("mmproj-F16.gguf", 600_000_000, HfFileKind.Projector),
            file("m-BF16-00001-of-00002.gguf", 9_000_000_000, HfFileKind.Split(1, 2)),
        ).map { OnDeviceDetailViewModel.option(it, 49_152, 32_768, phone) }
        val picked = OnDeviceDetailViewModel.recommend(files)
        assertEquals("Q4_K_M", picked.single { it.recommended }.quant)
        assertTrue(picked.takeWhile { it.usable }.size == 3, "usable files first")
        assertFalse(picked.first { it.fileName.startsWith("mmproj") }.usable)
        assertNotNull(picked.first { it.fileName.contains("00001") }.problem)

        // On a 2 GB phone Q4_K_M is too large: the largest that fits is picked instead.
        val tiny = DeviceMemory(2 * gib, null, gib, false)
        val onTiny = OnDeviceDetailViewModel.recommend(
            listOf(file("m-Q4_K_M.gguf", 1_200_000_000), file("m-Q2_K.gguf", 500_000_000)).map { OnDeviceDetailViewModel.option(it, 49_152, 32_768, tiny) },
        )
        assertEquals("Q2_K", onTiny.single { it.recommended }.quant)
    }

    private fun hf(name: String, size: Long) = HfFile(name, size, "a".repeat(64), HfFileKind.Model)

    private fun opts(memory: DeviceMemory, vararg files: HfFile) = files.map { OnDeviceDetailViewModel.option(it, 49_152, 32_768, memory) }

    private fun recommended(options: List<QuantOption>) = options.filter { it.recommended }.map { it.fileName }

    @Test
    fun aPinnedFileThatIsTooLargeLosesTheRecommendationToAQuantThatFits() {
        val tiny = DeviceMemory(2 * gib, null, gib, false)
        val options = opts(tiny, hf("m-Q8_0.gguf", 3_000_000_000), hf("m-Q4_K_M.gguf", 1_200_000_000), hf("m-Q2_K.gguf", 500_000_000))
        assertEquals(Fit.TooLarge, options.first { it.fileName == "m-Q8_0.gguf" }.fit)
        val picked = OnDeviceDetailViewModel.recommend(options, preferred = "m-Q8_0.gguf")
        assertEquals(listOf("m-Q2_K.gguf"), recommended(picked))
    }

    @Test
    fun aPinnedFileThatFitsStaysRecommended() {
        val options = opts(phone, hf("m-Q8_0.gguf", 2_000_000_000), hf("m-Q4_K_M.gguf", 1_200_000_000))
        assertEquals(listOf("m-Q8_0.gguf"), recommended(OnDeviceDetailViewModel.recommend(options, preferred = "m-Q8_0.gguf")))
        assertEquals(listOf("m-Q4_K_M.gguf"), recommended(OnDeviceDetailViewModel.recommend(options)))
    }

    @Test
    fun aMomentOfLowMemoryDoesNotMoveThePickToTheSmallestFile() {
        // #674: Android's lowMemory flag is momentary. On a 12 GB phone every file fits once it clears.
        val calm = DeviceMemory(12 * gib, null, 6 * gib, false)
        val pressed = calm.copy(lowMemory = true)
        fun files(memory: DeviceMemory) =
            opts(memory, hf("m-Q8_0.gguf", 4_300_000_000), hf("m-Q4_K_M.gguf", 2_500_000_000), hf("m-Q2_K.gguf", 1_700_000_000))
        val options = files(pressed)
        assertTrue(options.all { it.fit == Fit.Tight }, "the live verdict still warns while Android is short on memory")
        val catalogue = OnDeviceDetailViewModel.recommend(options, preferred = "m-Q4_K_M.gguf")
        assertEquals(listOf("m-Q4_K_M.gguf"), recommended(catalogue))
        assertEquals("m-Q4_K_M.gguf", OnDeviceDetailViewModel.preselect(catalogue))
        assertEquals(listOf("m-Q4_K_M.gguf"), recommended(OnDeviceDetailViewModel.recommend(options)), "a search result too")
        // The flag toggling while the screen is open doesn't change the pick.
        assertEquals(
            OnDeviceDetailViewModel.preselect(OnDeviceDetailViewModel.recommend(files(calm), preferred = "m-Q4_K_M.gguf")),
            OnDeviceDetailViewModel.preselect(catalogue),
        )
    }

    @Test
    fun aPinnedFileThatIsOnlyTightStaysRecommendedOverTheSmallest() {
        // 8 GB phone: both files are above 65 % of its memory but below all of it, so both are Tight.
        val options = opts(phone, hf("m-Q8_0.gguf", 6_000_000_000), hf("m-Q4_K_M.gguf", 5_000_000_000))
        assertTrue(options.all { it.fit == Fit.Tight })
        val picked = OnDeviceDetailViewModel.recommend(options, preferred = "m-Q8_0.gguf")
        assertEquals(listOf("m-Q8_0.gguf"), recommended(picked))
        assertEquals("m-Q8_0.gguf", OnDeviceDetailViewModel.preselect(picked))
    }

    @Test
    fun anUnquantisedFileIsSkippedWhileAQuantisedOneFits() {
        val big = DeviceMemory(24 * gib, null, 12 * gib, false)
        val options = opts(big, hf("m-F16.gguf", 8_000_000_000), hf("m-Q8_0.gguf", 4_300_000_000))
        assertEquals(listOf("m-Q8_0.gguf"), recommended(OnDeviceDetailViewModel.recommend(options)))
        val only16 = opts(big, hf("m-BF16.gguf", 8_000_000_000))
        assertEquals(listOf("m-BF16.gguf"), recommended(OnDeviceDetailViewModel.recommend(only16)))
    }

    @Test
    fun aSingleQuantIsRecommended() {
        assertEquals(listOf("m-Q6_K.gguf"), recommended(OnDeviceDetailViewModel.recommend(opts(phone, hf("m-Q6_K.gguf", 1_500_000_000)))))
    }

    @Test
    fun unknownMemoryRecommendsQ4KMAndEverythingIsUnknown() {
        val unknown = DeviceMemory(0, null, 0, false)
        val picked = OnDeviceDetailViewModel.recommend(opts(unknown, hf("m-Q8_0.gguf", 2_000_000_000), hf("m-Q4_K_M.gguf", 1_200_000_000), hf("m-Q2_K.gguf", 700_000_000)))
        assertTrue(picked.all { it.fit == Fit.Unknown })
        assertEquals(listOf("m-Q4_K_M.gguf"), recommended(picked))
    }

    @Test
    fun whenNothingFitsTheSmallestUsableFileIsPreselectedButNotRecommended() {
        val tiny = DeviceMemory(gib, null, gib / 2, false)
        val picked = OnDeviceDetailViewModel.recommend(opts(tiny, hf("m-Q8_0.gguf", 4_000_000_000), hf("m-Q4_K_M.gguf", 2_400_000_000)), preferred = "m-Q8_0.gguf")
        assertTrue(picked.all { it.fit == Fit.TooLarge })
        assertEquals(emptyList(), recommended(picked))
        assertEquals("m-Q4_K_M.gguf", OnDeviceDetailViewModel.preselect(picked))
    }

    @Test
    fun unknownMemoryWithoutQ4KMPicksTheMiddleQuantNotTheLargest() {
        val unknown = DeviceMemory(0, null, 0, false)
        val picked = OnDeviceDetailViewModel.recommend(
            opts(unknown, hf("m-Q8_0.gguf", 2_000_000_000), hf("m-Q5_K_M.gguf", 1_400_000_000), hf("m-Q3_K_M.gguf", 1_000_000_000)),
        )
        assertEquals(listOf("m-Q5_K_M.gguf"), recommended(picked))
    }

    @Test
    fun aFileWithoutAQuantInItsNameDoesNotWinTheLargestFileRule() {
        val big = DeviceMemory(24 * gib, null, 12 * gib, false)
        val picked = OnDeviceDetailViewModel.recommend(opts(big, hf("model.gguf", 8_000_000_000), hf("m-Q6_K.gguf", 3_300_000_000)))
        assertEquals(listOf("m-Q6_K.gguf"), recommended(picked))
    }

    @Test
    fun aSearchResultCountsTheKvCacheWithAFallbackUntilItsShapeIsKnown() {
        val f = hf("m-Q4_K_M.gguf", 1_200_000_000)
        val overhead = GgufMemory.estimate(f.sizeBytes, null, 0)
        val fallback = OnDeviceDetailViewModel.option(f, null, null, phone).ramBytes!!
        assertTrue(fallback > overhead, "the KV cache is counted")
        assertEquals(GgufMemory.estimate(f.sizeBytes, GgufMemory.FALLBACK_KV_BYTES_PER_TOKEN, 16_384), fallback)
        // A small model (Gemma 3 1B: 26 KiB per token) needs less than the fallback assumes.
        val known = OnDeviceDetailViewModel.option(f, 26L * 1024, 32_768, phone).ramBytes!!
        assertTrue(known < fallback)
        assertEquals(GgufMemory.estimate(f.sizeBytes, 26L * 1024, 16_384), known)
    }
}
