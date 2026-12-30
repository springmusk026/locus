package dev.locus.feature.settings

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.setContent
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** Settings' pages move as every other screen's do (docs/design/design-system.md, "Page motion"): the hub keeps its place under a page. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h480dp-mdpi")
class SettingsPagesTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @After
    fun closeHost() {
        scenario?.close()
        animationScale(1f)
    }

    private fun animationScale(scale: Float) = Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, scale)

    private fun show() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    SettingsScreen(
                        state = SettingsUiState(loading = false),
                        onBack = {}, onOpenConnectors = {},
                        onSaveProvider = { _, _, _, _, _ -> }, onDeleteProvider = {}, onSetDefault = {}, onSetPolicy = { _, _ -> }, onSaveInstructions = {},
                        onProbe = { _, _, _ -> }, onSaveSsh = { _, _, _, _, _ -> }, onDeleteSsh = {}, onModelAction = { _, _ -> }, onSetIntegrationKey = { _, _, _ -> },
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    private fun back(step: (OnBackPressedDispatcher) -> Unit) {
        scenario!!.onActivity { step(it.onBackPressedDispatcher) }
        compose.waitForIdle()
    }

    private fun event(progress: Float) = BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT)

    /** The hub scrolled down to SSH machines, with that page opened from it. */
    private fun openSsh() {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(HOSTS))
        compose.onNodeWithText(FIRST).assertDoesNotExist()
        compose.onNodeWithText(HOSTS).performClick()
        compose.waitForIdle()
    }

    @Test
    fun `the hub is where it was left after a page`() {
        show()
        openSsh()
        back { it.onBackPressed() }
        compose.onNodeWithText(HOSTS).assertExists()
        compose.onNodeWithText(FIRST).assertDoesNotExist()
        scenario!!.onActivity { assertEquals(false, it.onBackPressedDispatcher.hasEnabledCallbacks(), "back from the hub is the app's") }
    }

    @Test
    fun `the back gesture peeks at the hub where it was left`() {
        show()
        openSsh()
        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.4f)) }
        compose.onNodeWithText(HUB_TITLE).assertExists()
        compose.onNodeWithText(FIRST).assertDoesNotExist()
    }

    @Test
    fun `with Remove animations the gesture doesn't peek, and letting go still goes back`() {
        animationScale(0f)
        show()
        openSsh()
        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.4f)) }
        compose.onNodeWithText(HUB_TITLE).assertDoesNotExist()
        back { it.onBackPressed() }
        compose.onNodeWithText(HUB_TITLE).assertExists()
    }

    private companion object {
        const val HUB_TITLE = "Settings"
        const val FIRST = "Search settings"
        const val HOSTS = "SSH machines"
    }
}
