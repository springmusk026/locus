package dev.locus.feature.settings

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.VoiceSettings
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import kotlin.test.assertEquals

/** Settings → Voice: a warning that comes or goes while the speech model is typed never ends the typing, and is seen where it happens. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h420dp-mdpi")
class OwnVoiceTypingTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val providers = listOf(ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6-luna"))
    private var voice by mutableStateOf(VoiceSettings())

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private val field = hasSetTextAction() and hasText("Speech model")
    private fun fact(id: String) = "OpenAI retires $id on"
    private val spoken = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    /** The page on a saved [model], as the app shows it: each change is saved and comes back. The field has focus. */
    private fun edit(model: String) {
        voice = VoiceSettings(own = OwnVoice(on = true, providerId = "o", model = model))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    val retirement = ownVoiceRetirement(voice.own, providers, Instant.parse("2026-12-25T00:00:00Z"))
                    VoiceSettingsPage(voice, onBack = {}, onChange = { change -> voice = change(voice) }, own = OwnVoiceUi(providers, retirement = retirement))
                }
            }
        }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(field)
        compose.onNode(field).performClick()
        compose.onNode(field).performTextInputSelection(TextRange(model.length))
        compose.onNode(field).assertIsFocused()
    }

    /** [performTextInput] would take the focus back by itself, so it's checked after every key. */
    private fun type(text: String) = text.forEach {
        compose.onNode(field).performTextInput(it.toString())
        compose.waitForIdle()
        compose.onNode(field).assertIsFocused()
    }

    private fun backspace() {
        compose.onNode(field).performKeyInput { pressKey(Key.Backspace) }
        compose.waitForIdle()
        compose.onNode(field).assertIsFocused()
    }

    @Test
    fun `typing on past a retiring id keeps the field and saves the whole id`() {
        edit("")
        type("tts-1")
        // Seen and read out next to the field: the banner above the providers is out of view here.
        compose.onNode(hasText(fact("tts-1"), substring = true) and spoken).assertIsDisplayed()
        type("-")
        compose.onAllNodesWithText("OpenAI retires", substring = true).assertCountEquals(0)
        type("hd")
        assertEquals("tts-1-hd", voice.own.model)
        compose.onNodeWithText(fact("tts-1-hd"), substring = true).assertIsDisplayed()
        compose.onNode(field).assertIsDisplayed()
    }

    @Test
    fun `typing a dated id after its shorter one keeps the field`() {
        edit("")
        type("gpt-4o-mini-tts-2025-12-15")
        assertEquals("gpt-4o-mini-tts-2025-12-15", voice.own.model)
    }

    @Test
    fun `changing a retiring model as the warning asks keeps the field`() {
        edit("tts-1")
        repeat("tts-1".length) { backspace() }
        assertEquals("", voice.own.model)
        type("new")
        assertEquals("new", voice.own.model)
    }
}
