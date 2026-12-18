package dev.locus.core.designsystem

import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertEquals

/** Titles Locus stores on a chat stay stored in English and are worded when shown (#579). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatTitlesTest {

    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        return context.createConfigurationContext(config).resources
    }

    private val english = resources(Locale.US)
    private val spanish = resources(Locale.forLanguageTag("es"))

    private val stored = listOf("New chat", "Untitled chat", "Scheduled: Resumen · 18/12/26 7:00", "Event: Backups · 18/12/26 9:12", "Trip to Lisbon", "")

    @Test
    fun `in English a stored title shows as stored`() {
        stored.forEach { assertEquals(it, chatTitleText(it).asString(english)) }
    }

    @Test
    fun `in Spanish Locus's own titles are Spanish and the user's stay as they are`() {
        assertEquals(
            listOf("Chat nuevo", "Chat sin título", "Programada: Resumen · 18/12/26 7:00", "Evento: Backups · 18/12/26 9:12", "Trip to Lisbon", ""),
            stored.map { chatTitleText(it).asString(spanish) },
        )
    }

    @Test
    fun `the sentinels are what core stores`() {
        assertEquals("New chat", StoredChatTitles.NEW)
        assertEquals("Untitled chat", StoredChatTitles.UNTITLED)
        assertEquals("Scheduled: ", StoredChatTitles.SCHEDULED)
        assertEquals("Event: ", StoredChatTitles.EVENT)
    }
}
