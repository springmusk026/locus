package dev.locus.feature.chat

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.settingsPath
import dev.locus.core.model.SettingsDestination
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertTrue

/**
 * What the chat says when the saved keys can't be read. Trying again doesn't help when they need a reset, so
 * each text names the page that shows what's wrong and offers the reset, as that page is called in the app's language.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ClosedKeysWordsTest {
    @Test
    fun `a refusal for unreadable saved keys names Diagnostics in every language`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        listOf("en", "es", "pt", "zh-Hans", "ar").forEach { tag ->
            val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
            val resources = context.createConfigurationContext(config).resources
            val page = settingsPath(resources, SettingsDestination.Diagnostics)
            val texts = listOf(
                resources.getString(R.string.chat_publish_failed_keys),
                resources.getString(R.string.external_attach_keys_closed, "notes.md", "Claude"),
            )
            texts.forEach { assertTrue(page in it, "$tag: $it") }
        }
    }
}
