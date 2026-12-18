package dev.locus.feature.chat

import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.llm.Fit
import dev.locus.core.llm.Need
import dev.locus.core.model.ModelRef
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** The send warning names a suggested model's provider the way Settings → Models does ([providerName], #579). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SendWarningNamesTest {

    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        return context.createConfigurationContext(config).resources
    }

    private val warning = SendWarning("deepseek-chat", Fit(listOf(Need.VISION), emptyList()), ModelRef("p", "gemma"), "Gemma 4 E2B", suggestionProvider = "On this phone")

    @Test
    fun `in English the provider's saved name is shown as before`() {
        assertEquals("Gemma 4 E2B (On this phone)", warning.suggestionText(resources(Locale.US)))
    }

    @Test
    fun `in Spanish a preset's name is the one Settings shows`() {
        val spanish = resources(Locale.forLanguageTag("es"))
        assertEquals("Gemma 4 E2B (En este teléfono)", warning.suggestionText(spanish))
        assertEquals("Gemma 4 E2B", warning.copy(suggestionProvider = null).suggestionText(spanish))
    }
}
