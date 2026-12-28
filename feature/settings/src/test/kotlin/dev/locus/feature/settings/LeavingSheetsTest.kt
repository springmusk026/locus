package dev.locus.feature.settings

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.designsystem.UiText
import dev.locus.core.model.SshHost
import dev.locus.feature.settings.ondevice.DetailActions
import dev.locus.feature.settings.ondevice.DetailUiState
import dev.locus.feature.settings.ondevice.Engine
import dev.locus.feature.settings.ondevice.InstalledInfo
import dev.locus.feature.settings.ondevice.ModelInfo
import dev.locus.feature.settings.ondevice.OnDeviceModelDetail
import dev.locus.feature.settings.ondevice.gb
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import kotlin.test.assertTrue

/** A sheet on its way out still says what it said, though its own button changed what it was about (docs/design/design-system.md, "How a sheet comes and goes"). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1600dp-mdpi")
class LeavingSheetsTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false, content = content) } }
        compose.waitForIdle()
    }

    private fun shows(text: String) = compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** Taps the confirming button called [label], and stops while the sheet slides away. */
    private fun confirm(label: String) {
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.onAllNodesWithText(label).onLast().performClick()
        repeat(4) { compose.mainClock.advanceTimeByFrame() }
        assertTrue(ShadowDialog.getLatestDialog().isShowing, "still on its way out")
    }

    private val model = ModelInfo("Gemma", UiText.Plain("Google"), null, Engine.LiteRt, null, null, null, null, true, null)
    private val installed = InstalledInfo("gemma", 2_588_147_712, null, null, null, null, null, "181938105e0e", true, null, false, true)

    @Test
    fun `a deleted model's question keeps its size and name`() {
        var state by mutableStateOf(DetailUiState(loading = false, info = model, installed = installed))
        show { OnDeviceModelDetail(state, onBack = {}, actions = DetailActions(delete = { state = state.copy(installed = null, info = null) })) }
        val delete = context.getString(R.string.settings_ondevice_detail_delete)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(delete))
        compose.onNodeWithText(delete).performClick()
        compose.waitForIdle()
        val said = context.getString(R.string.settings_ondevice_detail_delete_message, gb(installed.sizeBytes))
        assertTrue(shows(said))
        confirm(delete)
        assertTrue(shows(said))
        assertTrue(shows(context.getString(R.string.settings_ondevice_detail_delete_title, "Gemma")))
    }

    @Test
    fun `a removed machine's sheet doesn't turn into a new machine's`() {
        val host = SshHost("h1", "Mac mini", "mac.local", user = "sam", fingerprint = "SHA256:abc")
        var state by mutableStateOf(SettingsUiState(loading = false, sshHosts = listOf(host)))
        show {
            SettingsScreen(
                state = state,
                onBack = {}, onOpenConnectors = {},
                onSaveProvider = { _, _, _, _, _ -> }, onDeleteProvider = {}, onSetDefault = {}, onSetPolicy = { _, _ -> }, onSaveInstructions = {},
                onProbe = { _, _, _ -> }, onSaveSsh = { _, _, _, _, _ -> }, onDeleteSsh = { state = state.copy(sshHosts = emptyList()) },
                onModelAction = { _, _ -> }, onSetIntegrationKey = { _, _, _ -> },
            )
        }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("SSH machines"))
        compose.onNodeWithText("SSH machines").performClick()
        compose.onNodeWithText("Mac mini").performClick()
        val remove = context.getString(R.string.settings_ssh_remove)
        compose.onNodeWithText(remove).performScrollTo().performClick()
        confirm(remove)
        assertTrue(state.sshHosts.isEmpty())
        assertTrue(compose.onAllNodesWithText(remove, useUnmergedTree = true).fetchSemanticsNodes().size >= 2, "the editor's own Remove and the question's")
    }

    @Test
    fun `a model's screen says its name once it is known, not a stand-in first`() {
        val pane = SemanticsMatcher.keyIsDefined(SemanticsProperties.PaneTitle)
        var state by mutableStateOf(DetailUiState())
        show { OnDeviceModelDetail(state, onBack = {}, actions = DetailActions()) }
        compose.onNode(pane).assertDoesNotExist()
        state = DetailUiState(loading = false, info = model)
        compose.waitForIdle()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Gemma")).assertExists()
    }
}
