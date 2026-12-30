package dev.locus.feature.settings.ondevice

import androidx.compose.runtime.Composable
import dev.locus.core.designsystem.UiText
import dev.locus.core.ondevice.gguf.HfRepo
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/** The on-device model library and the search on Hugging Face. */
class OnDeviceListsScreenshots : ScreenshotTest() {
    private fun offer(name: String, publisher: String, engine: Engine, gigabytes: Double, fit: Fit) = DiscoverItem(
        ModelKey.Catalog(name), name, publisher, "Good at everyday questions and short tasks.", engine, (gigabytes * 1e9).toLong(), null, fit,
        tools = true, license = "Apache 2.0", quant = "Q4_K_M".takeIf { engine == Engine.LlamaCpp }, params = null, warning = null,
    )

    private val offers = listOf(
        offer("Gemma 4 E2B", "Google (LiteRT community)", Engine.LiteRt, 2.6, Fit.Fits),
        offer("Qwen3 4B Instruct", "unsloth", Engine.LlamaCpp, 2.5, Fit.Fits),
        offer("Llama 4 Scout 17B 16E Instruct", "unsloth", Engine.LlamaCpp, 9.8, Fit.TooLarge),
    )
    private val installed = InstalledItem(ModelKey.LiteRt("gemma"), "gemma", "Gemma 4 E2B", Engine.LiteRt, 2_588_147_712, true, UiText.Plain("Loaded"), Fit.Fits, inUse = true)

    @Composable
    private fun Library(state: LibraryUiState) = OnDeviceLibrary(state, OnDeviceNavigation({}, {}, {}), LibraryActions())

    @Composable
    private fun Search(state: SearchUiState) = OnDeviceSearch(state, {}, {}, {}, {}, {})

    @Test fun library() = snap("settings-ondevice-library", heightDp = 1200, variants = Variant.look) {
        Library(LibraryUiState(loading = false, installed = listOf(installed), discover = offers, discoverAll = offers))
    }

    @Test fun libraryEmpty() = snap("settings-ondevice-library-empty", heightDp = 1200) { Library(LibraryUiState(loading = false, discover = offers, discoverAll = offers)) }

    @Test fun search() = snap("settings-ondevice-search", variants = Variant.look) {
        val repos = listOf(HfRepo("unsloth/Qwen3-8B-GGUF", 512_000, 730, false, "apache-2.0", null), HfRepo("bartowski/google_gemma-4-12b-it-qat-GGUF", 98_000, 210, true, "gemma", null))
        Search(SearchUiState("qwen", results = SearchResults.Results("qwen", repos)))
    }

    @Test fun searchIdle() = snap("settings-ondevice-search-idle") { Search(SearchUiState()) }

    @Test fun searchNothing() = snap("settings-ondevice-search-nothing") { Search(SearchUiState("zzqq", results = SearchResults.Results("zzqq", emptyList()))) }
}
