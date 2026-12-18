package dev.locus.feature.chat

import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.agent.RunNote
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The chat's notes made of several translated sentences join them the language's way: no space in Chinese. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SentenceJoinTest {

    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        return context.createConfigurationContext(config).resources
    }

    private val english = resources(Locale.US)
    private val chinese = resources(Locale.forLanguageTag("zh-Hans"))

    @Test
    fun `a rewind note keeps the English the core writes`() {
        assertEquals(RunNote.Rewound(3, 1).english, runNoteInWords(english, RunNote.Rewound(3, 1)))
    }

    @Test
    fun `Chinese sentences take no space between them`() {
        val note = runNoteInWords(chinese, RunNote.Rewound(3, 1))
        assertFalse("。 " in note, note)
        val fellBack = runNoteInWords(chinese, RunNote.FellBack("A", "B", emptyList(), unconfirmed = "x"))
        assertFalse("。 " in fellBack, fellBack)
    }
}
