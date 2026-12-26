package dev.locus.feature.chat.voice

import android.speech.SpeechRecognizer
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What voice mode's ears try next when a recognizer can't do the language asked for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EarsRouteTest {
    private val unavailable = SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE

    @Test
    fun `without a language asked for it falls back as it always did`() {
        val route = EarsRoute({ true })
        assertFalse(route.ask(null))
        assertTrue(route.onDevice)
        assertTrue(route.next(unavailable, onDevice = true, ready = false))
        assertFalse(route.onDevice)
        assertTrue(route.preferOffline)
        assertTrue(route.next(SpeechRecognizer.ERROR_NETWORK, onDevice = false, ready = true))
        assertFalse(route.preferOffline)
        assertFalse(route.next(unavailable, onDevice = false, ready = false))
        assertFalse(route.languageRefused)
    }

    @Test
    fun `a language nobody has ends where listening without one begins`() {
        val route = EarsRoute({ true })
        assertTrue(route.ask("es-ES"))
        assertFalse(route.ask("es-ES"))
        val tried = mutableListOf<Triple<Boolean, Boolean, String?>>()
        do tried += Triple(route.onDevice, route.preferOffline, route.language) while (route.next(unavailable, route.onDevice, ready = false))
        assertEquals(
            listOf(
                Triple(true, true, "es-ES"), Triple(false, true, "es-ES"), Triple(false, false, "es-ES"),
                Triple(true, true, null), Triple(false, true, null), Triple(false, false, null),
            ),
            tried,
        )
        assertTrue(route.languageRefused)
        // Another choice in Settings starts over.
        assertTrue(route.ask("pt-BR"))
        assertEquals("pt-BR", route.language)
        assertTrue(route.onDevice)
    }

    @Test
    fun `without a system recognizer the on-device one is asked without the language next`() {
        val route = EarsRoute({ true }, systemAvailable = { false }).apply { ask("es-ES") }
        assertTrue(route.next(unavailable, onDevice = true, ready = false))
        assertTrue(route.onDevice)
        assertNull(route.language)
        assertTrue(route.languageRefused)
        assertFalse(route.next(unavailable, onDevice = true, ready = false))
    }

    @Test
    fun `other errors don't give the language up`() {
        val route = EarsRoute({ false }).apply { ask("es-ES") }
        for (error in listOf(SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_RECOGNIZER_BUSY)) {
            assertFalse(route.next(error, onDevice = false, ready = false))
        }
        assertEquals("es-ES", route.language)
    }

    @Test
    fun `before Android 12 a recognizer that won't start is asked without the language`() {
        val route = EarsRoute({ false }, sdk = 30).apply { ask("es-ES") }
        assertFalse(route.next(SpeechRecognizer.ERROR_CLIENT, onDevice = false, ready = true))
        assertTrue(route.next(SpeechRecognizer.ERROR_CLIENT, onDevice = false, ready = false))
        assertNull(route.language)
        assertFalse(route.next(SpeechRecognizer.ERROR_CLIENT, onDevice = false, ready = false))
    }

    @Test
    fun `Locus's languages are named with a region, the phone's when it has one`() {
        fun tag(locale: String, vararg phone: String) = recognizerLanguage(Locale.forLanguageTag(locale), phone.map(Locale::forLanguageTag))
        assertEquals("es-ES", tag("es", "en-US"))
        assertEquals("es-MX", tag("es", "en-US", "es-MX"))
        assertEquals("es-AR", tag("es-AR", "es-MX"))
        assertEquals("pt-BR", tag("pt"))
        assertEquals("ar-EG", tag("ar"))
        assertEquals("zh-CN", tag("zh-Hans", "zh-Hant-TW"))
        assertEquals("zh-SG", tag("zh-Hans", "zh-Hans-SG"))
        assertEquals("en-US", tag("en"))
    }
}
