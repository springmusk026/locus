package dev.locus.feature.settings

import android.content.ComponentName
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.speech.RecognitionService
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.VoiceSettings
import kotlin.test.assertEquals
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Settings → Voice → Language to listen for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h2000dp-mdpi")
class VoiceLanguageTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var voice by mutableStateOf(VoiceSettings())

    @After
    fun tearDown() {
        scenario?.close()
    }

    private fun row(text: String) = compose.run {
        onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))
        onNode(hasText(text))
    }

    @Test
    fun `the phone's language until the user chooses Locus's, and back`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val recognizer = ComponentName(context, "Recognizer")
        shadowOf(context.packageManager).run {
            addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
            addServiceIfNotPresent(recognizer)
            addIntentFilterForService(recognizer, IntentFilter(RecognitionService.SERVICE_INTERFACE))
        }
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { VoiceSettingsPage(voice, onBack = {}, onChange = { change -> voice = change(voice) }) } }
        }
        val phone = context.getString(R.string.settings_voice_language_phone_title)
        val app = context.getString(R.string.settings_voice_language_app_title)
        row(phone).assertIsSelected()
        row(app).performClick()
        compose.waitForIdle()
        assertEquals(VoiceSettings(listenInAppLanguage = true), voice)
        row(app).assertIsSelected()
        row(phone).performClick()
        compose.waitForIdle()
        assertEquals(VoiceSettings(), voice)
    }

    @Test
    fun `the phone chooses the speech app until the user does, and one that is gone stays listed`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).run {
            addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
            addOrUpdateService(
                ServiceInfo().apply {
                    packageName = "com.example.dictation"
                    name = "com.example.dictation.Listener"
                    exported = true
                    applicationInfo = ApplicationInfo().apply { packageName = "com.example.dictation" }
                },
            )
            addIntentFilterForService(ComponentName("com.example.dictation", "com.example.dictation.Listener"), IntentFilter(RecognitionService.SERVICE_INTERFACE))
        }
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { VoiceSettingsPage(voice, onBack = {}, onChange = { change -> voice = change(voice) }) } }
        }
        val automatic = context.getString(R.string.settings_voice_app_auto_title)
        row(automatic).assertIsSelected()
        row("com.example.dictation").performClick()
        compose.waitForIdle()
        assertEquals(VoiceSettings(recognizer = "com.example.dictation/.Listener"), voice)
        voice = VoiceSettings(recognizer = "com.example.gone/.Listener")
        compose.waitForIdle()
        row("com.example.gone").assertIsSelected()
        row(automatic).performClick()
        compose.waitForIdle()
        assertEquals(VoiceSettings(), voice)
    }
}
