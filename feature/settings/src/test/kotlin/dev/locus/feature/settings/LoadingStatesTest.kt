package dev.locus.feature.settings

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.onContainer
import dev.locus.core.model.AppearanceSettings
import dev.locus.core.model.HelperPrompt
import dev.locus.core.model.HelperPrompts
import dev.locus.core.model.SiteLogin
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/**
 * The Settings pages that read something before they can draw show a delayed spinner meanwhile, not a blank
 * page or a placeholder that jumps (docs/design/design-system.md, "States"), and the real content once it arrives.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h900dp")
class LoadingStatesTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        // Animations on, so LoadingState's 300 ms delay is real and the test clock controls it.
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { content() } }
        }
    }

    private val spinner = SemanticsMatcher("an indeterminate progress indicator") {
        it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) == ProgressBarRangeInfo.Indeterminate
    }

    private fun spinnerCount(): Int = compose.onAllNodes(spinner).fetchSemanticsNodes().size

    private fun waitPastDelay() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(LOADING_DELAY_PAST_MS)
        compose.waitForIdle()
    }

    @Test
    fun `saved logins shows a spinner while the vault is read, then the list`() {
        var state by mutableStateOf(SavedLoginsState())
        show { SavedLoginsSettings(state, onBack = {}, onSave = { _, _ -> }, onDelete = { _, _ -> }) }
        waitPastDelay()
        assertEquals(1, spinnerCount(), compose.onRoot().printToString())
        compose.onAllNodesWithText(context.getString(R.string.settings_logins_section)).assertCountEquals(0)

        state = SavedLoginsState(loading = false, logins = listOf(SiteLogin("1", "https://github.com", "alice", "pw")))
        compose.waitForIdle()
        assertEquals(0, spinnerCount())
        compose.onNodeWithText(context.getString(R.string.settings_logins_section)).assertExists()
    }

    @Test
    fun `appearance shows a spinner, not the defaults, until the stored choice is read`() {
        var stored by mutableStateOf<AppearanceSettings?>(null)
        show { AppearanceOrLoading(stored, onBack = {}, onChange = {}) }
        waitPastDelay()
        assertEquals(1, spinnerCount())
        compose.onAllNodesWithText(context.getString(R.string.settings_appearance_theme_section)).assertCountEquals(0)

        stored = AppearanceSettings()
        compose.waitForIdle()
        assertEquals(0, spinnerCount())
        compose.onNodeWithText(context.getString(R.string.settings_appearance_theme_section)).assertExists()
    }

    @Test
    fun `models shows a spinner, not an empty Add a provider, until the providers are read`() {
        var state by mutableStateOf(SettingsUiState())
        show {
            ModelsSettings(
                state, onBack = {}, onSaveProvider = { _, _, _, _, _ -> }, onDeleteProvider = {}, onSetDefault = {},
                onModelAction = { _, _ -> }, onListModels = { _, _, _ -> },
            )
        }
        waitPastDelay()
        assertEquals(1, spinnerCount())
        compose.onAllNodesWithText(context.getString(R.string.settings_models_add_provider)).assertCountEquals(0)

        state = SettingsUiState(loading = false)
        compose.waitForIdle()
        assertEquals(0, spinnerCount())
        compose.onNodeWithText(context.getString(R.string.settings_models_add_provider)).assertExists()
    }

    @Test
    fun `a helper prompt's problem is in the critical on-container text colour`() {
        val text = "no placeholders here"
        val problem = HelperPrompts.check(HelperPrompt.TITLE, text).errors.first()
        val actual = colourOf(HelperPrompt.TITLE, text, problem)
        assertEquals(expected(Tone.Critical), actual)
    }

    @Test
    fun `a helper prompt's warning is in the caution on-container text colour`() {
        val text = "Title for {chat} {bogus}"
        val warning = HelperPrompts.check(HelperPrompt.TITLE, text).warnings.first()
        val actual = colourOf(HelperPrompt.TITLE, text, warning)
        assertEquals(expected(Tone.Caution), actual)
    }

    private var onContainer = mutableMapOf<Tone, Color>()

    private fun expected(tone: Tone): Color = onContainer.getValue(tone)

    private fun colourOf(prompt: HelperPrompt, saved: String, message: String): Color {
        show {
            onContainer[Tone.Critical] = Tone.Critical.onContainer()
            onContainer[Tone.Caution] = Tone.Caution.onContainer()
            // In inspection mode the sheet draws in place, as in a render.
            CompositionLocalProvider(LocalInspectionMode provides true) {
                HelperPromptSheet(prompt, saved = saved, onSave = {}, onDismiss = {})
            }
        }
        compose.waitForIdle()
        return textColour(message)
    }

    private fun textColour(text: String): Color {
        val node = compose.onNodeWithText(text).fetchSemanticsNode()
        val results = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        return results.first().layoutInput.style.color
    }

    private companion object {
        /** Past LoadingState's 300 ms delay. */
        const val LOADING_DELAY_PAST_MS = 400L
    }
}
