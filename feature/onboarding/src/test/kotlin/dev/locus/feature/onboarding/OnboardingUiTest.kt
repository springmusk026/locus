package dev.locus.feature.onboarding

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.designsystem.ProvideSettingsLinks
import dev.locus.core.model.AppSettings
import dev.locus.core.model.SettingsDestination
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Onboarding's copy and links (#556) and its main buttons at 200 % font (#547): the model step's Skip
 * says "Skip for now", Done's Machines and Integrations rows open their Settings pages when nothing is
 * set up, and the bottom button grows with its label instead of clipping it.
 */
@RunWith(RobolectricTestRunner::class)
// Native graphics, so text has its real size (the legacy mode measures it as nothing).
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class OnboardingUiTest {

    @get:Rule val compose = createEmptyComposeRule()

    @get:Rule val main = MainDispatcherRule()

    private val scope = CoroutineScope(SupervisorJob())
    private val opened = mutableListOf<SettingsDestination>()
    private var scenario: ActivityScenario<ComponentActivity>? = null

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
        RuntimeEnvironment.setFontScale(1f)
        scope.cancel()
    }

    private fun vm(step: Step? = null): OnboardingViewModel {
        val g = TestGraph(scope, AppSettings())
        return main.own(
            OnboardingViewModel(
                SavedStateHandle(), g.settingsRepository, g.tools, g.onDeviceModels, g.onDevice, g.linux, g.linuxSetup, g.ssh,
                g.library, g.conversations, g.home, g.access, g.chatGpt, g.helper, g.telegram, g.email, g.reachMe, g.updates(), g.io, dev.locus.core.data.store.StoreBuild(),
            ),
        ).also { vm -> step?.let(vm::go) }
    }

    private fun show(vm: OnboardingViewModel, fontScale: Float = 1f, content: @Composable () -> Unit) {
        RuntimeEnvironment.setFontScale(fontScale)
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { ProvideSettingsLinks({ d -> opened += d }, content) } }
        }
        // The persona loads from disk on IO; the compose clock drives the view model's main dispatcher.
        compose.waitUntil(10_000) { vm.personaLoaded }
        compose.waitForIdle()
    }

    @Test
    fun `the model step offers Skip for now and the steps after it Skip`() {
        val model = vm(Step.Provider)
        show(model) { OnboardingRoute(onFinish = {}, onExit = {}, viewModel = model) }
        compose.onNodeWithText("Skip for now").assertExists()
        compose.onNodeWithText("Skip").assertDoesNotExist()
        compose.onNodeWithText("Skip for now").performClick()
        compose.waitForIdle()
        assertEquals(Step.Identity, model.step)
        compose.onNodeWithText("Skip").assertExists()
        compose.onNodeWithText("Skip for now").assertDoesNotExist()
    }

    @Test
    fun `Done's Machines and Integrations rows open their Settings pages when nothing is set up`() {
        val done = vm(Step.Done)
        show(done) { OnboardingRoute(onFinish = {}, onExit = {}, viewModel = done) }
        compose.onNodeWithText("Machines").performScrollTo().performClick()
        compose.onNodeWithText("Integrations").performScrollTo().performClick()
        assertEquals(listOf(SettingsDestination.Ssh, SettingsDestination.Integrations), opened)
    }

    @Test
    fun `a plain http address on the internet warns on the model and connectors steps, a home one doesn't`() {
        val warning = "Unencrypted connection to a public address"
        val model = vm(Step.Provider)
        model.pickPreset(model.presets.first { it.name == "OpenRouter" })
        show(model) { OnboardingRoute(onFinish = {}, onExit = {}, viewModel = model) }
        fun address(url: String) {
            scenario!!.onActivity { model.editProvider { it.copy(baseUrl = url) } }
            compose.waitForIdle()
        }
        address("http://192.168.1.20:11434/v1")
        compose.onNodeWithText(warning, substring = true).assertDoesNotExist()
        address("http://api.example.com/v1")
        compose.onNodeWithText(warning, substring = true).assertExists()

        scenario!!.onActivity { model.go(Step.Connectors) }
        compose.waitForIdle()
        compose.onNodeWithText(warning, substring = true).assertDoesNotExist()
        // The server's form opens from its row, so the step isn't a page of fields.
        compose.onNodeWithText("MCP server").performScrollTo().performClick()
        compose.onNodeWithText("Server URL", substring = true).performScrollTo().performTextInput("http://mcp.example.com/mcp")
        compose.waitForIdle()
        compose.onNodeWithText(warning, substring = true).assertExists()
    }

    @Test
    fun `the consent is never ticked for the person, and Continue waits for it`() {
        val privacy = vm(Step.Privacy)
        show(privacy) { OnboardingRoute(onFinish = {}, onExit = {}, viewModel = privacy) }
        compose.onNodeWithText("Continue").assertIsNotEnabled()
        compose.onNodeWithText("I understand", substring = true).assertIsOff().performClick().assertIsOn()
        compose.onNodeWithText("Continue").assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(Step.Provider, privacy.step)
    }

    @Test
    fun `the profile in effect stays on the privacy page with what it means, and Change shows them all with the legend`() {
        val privacy = vm(Step.Privacy)
        show(privacy) { OnboardingRoute(onFinish = {}, onExit = {}, viewModel = privacy) }
        compose.onNodeWithText("Balanced").assertExists()
        compose.onNodeWithText("Asks before it writes files, runs commands or sends anything").assertExists()
        compose.onNodeWithText("Change").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("sending anything ask first", substring = true).assertExists()
        listOf("Careful", "Autonomous", "Never runs.").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("Careful").performScrollTo().performClick()
        assertEquals(PermissionProfile.Careful, privacy.profile)
    }

    @Test
    fun `without a model setup ends with the one thing left, not with ready`() {
        val done = vm(Step.Done)
        show(done) { OnboardingRoute(onFinish = {}, onExit = {}, viewModel = done) }
        compose.onNodeWithText("is ready", substring = true).assertDoesNotExist()
        compose.onNodeWithText("One thing left: a model").assertExists()
        compose.onNodeWithText("Choose a model").performClick()
        compose.waitForIdle()
        assertEquals(Step.Provider, done.step)
    }

    @Test
    fun `the bottom button's label isn't clipped at 200 percent font`() {
        val intro = vm()
        show(intro, fontScale = 2f) { OnboardingRoute(onFinish = {}, onExit = {}, viewModel = intro) }
        val label = compose.onNodeWithText("Get started", useUnmergedTree = true).fetchSemanticsNode()
        // A fixed 48dp button leaves the label less height than its line at 200 %, so it was cut top and bottom.
        assertFalse(label.textLayout().didOverflowHeight, "Get started is clipped")
    }

    @Test
    fun `the persona page's Save isn't clipped at 200 percent font`() {
        val persona = vm()
        show(persona, fontScale = 2f) { PersonaRoute(onBack = {}, viewModel = persona) }
        val labels = compose.onAllNodesWithText("Save", useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue(labels.isNotEmpty())
        labels.forEach { assertFalse(it.textLayout().didOverflowHeight, "Save is clipped") }
    }

    @Test
    fun `what to call you suggests the first name as soon as a name is typed`() {
        val identity = vm(Step.Identity)
        show(identity) { OnboardingRoute(onFinish = {}, onExit = {}, viewModel = identity) }
        compose.onNodeWithText("Your name").performScrollTo().performTextInput("Mira Example")
        // A placeholder shows in an empty field once it has the cursor.
        compose.onNodeWithText("What should it call you?").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Mira", useUnmergedTree = true).assertExists()
    }

    private fun SemanticsNode.textLayout(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        return layouts.single()
    }
}
