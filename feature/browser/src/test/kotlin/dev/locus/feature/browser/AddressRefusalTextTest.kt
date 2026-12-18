package dev.locus.feature.browser

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.browser.AddressInput
import dev.locus.core.browser.AddressRefusal
import dev.locus.core.browser.AddressRefusedException
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The address bar's refusal is data, worded in the app's language (#579). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AddressRefusalTextTest {

    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        return context.createConfigurationContext(config).resources
    }

    @Test
    fun `another scheme is refused as data, with the English as the message`() {
        val e = assertFailsWith<AddressRefusedException> { AddressInput.parse("intent://scan#Intent;end") }
        assertEquals(AddressRefusal.NOT_WEB, e.refusal)
        assertEquals(AddressInput.ONLY_WEB, e.message)
    }

    @Test
    fun `the refusal reads in the app's language`() {
        assertEquals(AddressInput.ONLY_WEB, addressRefusalText(resources(Locale.US), AddressRefusal.NOT_WEB))
        assertEquals("Aquí solo se abren direcciones web (http o https).", addressRefusalText(resources(Locale.forLanguageTag("es")), AddressRefusal.NOT_WEB))
    }
}
