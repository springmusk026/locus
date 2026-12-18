package dev.locus.core.ui

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.ondevice.MemoryGate
import dev.locus.core.ondevice.OnDeviceCatalog
import dev.locus.core.ondevice.RamCheck
import dev.locus.core.ondevice.RamWarning
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The on-device catalogue's descriptions and memory warnings follow the app's language (#578). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OnDeviceTextsTest {

    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        return context.createConfigurationContext(config).resources
    }

    private val english = resources(Locale.US)
    private val spanish = resources(Locale.forLanguageTag("es"))
    private val chinese = resources(Locale.forLanguageTag("zh-Hans"))

    private val checks = listOf(
        RamCheck(belowMinimum = true, lowNow = false, deviceGb = 7.46, minimumGb = 12),
        RamCheck(belowMinimum = true, lowNow = true, deviceGb = 6.0, minimumGb = 8),
        RamCheck(belowMinimum = false, lowNow = true, deviceGb = 16.0, minimumGb = 8),
    )

    @Test
    fun `every catalogue model has its description, and in English it is the catalogue's`() {
        OnDeviceCatalog.models.forEach { m ->
            assertTrue(m.id in ON_DEVICE_DESCRIPTION, m.id)
            assertEquals(m.description, m.descriptionText(english))
            assertEquals(m.description, onDeviceDescriptionText(english, m.description))
            assertNotEquals(m.description, m.descriptionText(chinese))
            assertNotEquals(m.description, onDeviceDescriptionText(spanish, m.description))
        }
        assertEquals("A model someone else wrote about", onDeviceDescriptionText(spanish, "A model someone else wrote about"))
    }

    @Test
    fun `the memory warning is data, and in English it is MemoryGate's sentence`() {
        checks.forEach { check ->
            val warning = MemoryGate.warningOf(check)!!
            assertEquals(MemoryGate.warning("Gemma 4 E4B", check), warning.text(english, "Gemma 4 E4B"))
        }
        assertEquals(null, MemoryGate.warningOf(RamCheck(belowMinimum = false, lowNow = false, deviceGb = 16.0, minimumGb = 8)))
    }

    @Test
    fun `in Spanish the warning is Spanish and the number has a decimal comma`() {
        val text = RamWarning.BelowMinimum(7.46, 12).text(spanish, "Gemma 4 E4B")
        assertEquals("Este teléfono tiene 7,5 GB de memoria; Gemma 4 E4B está pensado para 12 GB o más. Puede ir lento o fallar en este teléfono.", text)
        assertNotEquals(RamWarning.LowNow.english("Gemma 4 E2B"), RamWarning.LowNow.text(chinese, "Gemma 4 E2B"))
    }
}
