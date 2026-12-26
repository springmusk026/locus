package dev.locus.feature.settings.ondevice

import dev.locus.core.model.withAsciiNumber
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.ondevice.DeviceMemory
import dev.locus.core.ondevice.gguf.BackgroundMemoryWarning
import dev.locus.core.ondevice.gguf.GgufCatalog
import dev.locus.core.ondevice.gguf.GgufHeader
import dev.locus.core.ondevice.gguf.GgufImportCheck
import dev.locus.core.ondevice.gguf.GgufMemory
import dev.locus.core.ondevice.gguf.GgufOffer
import dev.locus.core.ondevice.gguf.HfFile
import dev.locus.core.ondevice.gguf.HfFileKind
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The note that a GGUF model goes over Google Play's background memory limit (#658), on every on-device screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackgroundMemoryNoteTest {
    private val mib = 1024L * 1024
    private val gib = 1024 * mib
    private val phone8 = DeviceMemory(8 * gib, null, 4 * gib, false)
    private val phone24 = DeviceMemory(24 * gib, null, 12 * gib, false)

    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(locale) }).resources
    }

    private fun hf(name: String, size: Long) = HfFile(name, size, "a".repeat(64), HfFileKind.Model)

    @Test fun `the note in English is core's sentence, and the other languages word it`() {
        val w = BackgroundMemoryWarning((2.6 * gib).toLong(), (1.75 * gib).toLong())
        val english = w.text(resources(Locale.US))
        assertEquals(w.english(), english)
        assertEquals(
            "This model uses about 2.6 GB that Android can't free up. In the background, apps on this phone should stay under 1.75 GB, " +
                "so Android may stop screen-off and scheduled runs that use it. A smaller model or quantisation is safer.",
            english,
        )
        listOf("es", "pt", "zh-Hans", "ar").forEach { tag ->
            val text = w.text(resources(Locale.forLanguageTag(tag)))
            assertNotEquals(english, text, tag)
            val digits = text.withAsciiNumber()
            assertTrue("2.6" in digits && "1.75" in digits, text)
        }
    }

    @Test fun `a model that is too large gets no note, it is refused anyway`() {
        val w = BackgroundMemoryWarning(3 * gib, (1.5 * gib).toLong())
        assertNull(backgroundNote(Fit.TooLarge, w))
        assertEquals(w, backgroundNote(Fit.Tight, w))
        assertEquals(w, backgroundNote(Fit.Fits, w))
        assertNull(backgroundNote(Fit.Fits, null))
    }

    @Test fun `a Hub file over the limit carries the note, one under it or on a phone without a limit doesn't`() {
        val big = OnDeviceDetailViewModel.option(hf("m-Q4_K_M.gguf", 1_200_000_000), 26L * 1024, 32_768, phone8)
        val note = assertNotNull(big.background)
        assertEquals((1.5 * gib).toLong(), note.ceilingBytes)
        assertNull(OnDeviceDetailViewModel.option(hf("m-Q4_K_M.gguf", 300 * mib), 26L * 1024, 32_768, phone8).background)
        assertNull(OnDeviceDetailViewModel.option(hf("m-Q4_K_M.gguf", 1_200_000_000), 26L * 1024, 32_768, phone24).background)
        // Not repacked: the same size as IQ3_M stays in the file mapping and fits.
        assertNull(OnDeviceDetailViewModel.option(hf("m-IQ3_M.gguf", 1_200_000_000), 26L * 1024, 32_768, phone8).background)
    }

    @Test fun `the file list and the import agree on the context for the same file`() {
        // 600 MiB of Q4_K_M at 28 KiB a token: under Play's 1.5 GB on an 8 GB phone only at 8K (GgufMemoryTest).
        val size = 600 * mib
        val kv = 28L * 2 * 256 * 2
        val option = OnDeviceDetailViewModel.option(hf("m-Q4_K_M.gguf", size), kv, 32_768, phone8)
        val header = GgufHeader(
            version = 3, tensorCount = 1, dataOffset = 0, requiredBytes = null,
            metadata = mapOf(
                "general.architecture" to "qwen2", "general.file_type" to 15L, "qwen2.context_length" to 32_768L, "qwen2.block_count" to 28L,
                "qwen2.attention.head_count_kv" to 2L, "qwen2.attention.key_length" to 128L, "qwen2.attention.value_length" to 128L,
            ),
        )
        val imported = GgufImportCheck.record(header, "gguf:m", "m-Q4_K_M.gguf", size, phone8, now = 0)
        assertEquals(8_192, imported.contextTokens)
        assertEquals(GgufMemory.estimate(size, kv, imported.contextTokens), option.ramBytes)
        assertEquals(imported.backgroundWarning(phone8), option.background)
    }

    @Test fun `a checked offer and a catalogue entry carry the note from their anonymous estimate`() {
        val offer = GgufOffer("M", "m.gguf", "https://example.com/m.gguf", 2_000_000_000, null, "example.com", null, ramBytes = 3 * gib, anonymousBytes = 2 * gib)
        assertEquals(BackgroundMemoryWarning(2 * gib, (1.5 * gib).toLong()), (OfferCheck.ready(offer, phone8)).background)
        assertNull(OfferCheck.ready(offer.copy(anonymousBytes = gib), phone8).background)
        assertNull(OfferCheck.ready(offer.copy(anonymousBytes = null), phone8).background)
        GgufCatalog.models.forEach { e ->
            assertEquals(e.backgroundWarning(phone8), DiscoverItem.of(e, phone8).background, e.id)
            assertNull(DiscoverItem.of(e, phone24).background, e.id)
        }
    }
}
