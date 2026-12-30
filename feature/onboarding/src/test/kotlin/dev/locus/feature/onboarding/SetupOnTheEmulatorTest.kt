package dev.locus.feature.onboarding

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Setup as tools/app_driver.py's `set_up` goes through it on GitHub's emulator: the same labels, found on what is on
 * screen and tapped where they stand, in that window without its bars. tools/test_app_driver.py checks that the labels are the same.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h796dp-280dpi")
class SetupOnTheEmulatorTest {

    @get:Rule val main = MainDispatcherRule()
    @get:Rule val compose = createEmptyComposeRule()

    private val scope = CoroutineScope(SupervisorJob())
    private var scenario: ActivityScenario<ComponentActivity>? = null

    @After
    fun tearDown() {
        scenario?.close()
        scope.cancel()
    }

    private fun vm(g: TestGraph) = main.own(
        OnboardingViewModel(
            SavedStateHandle(), g.settingsRepository, g.tools, g.onDeviceModels, g.onDevice, g.linux, g.linuxSetup, g.ssh, g.library, g.conversations, g.home, g.access,
            g.chatGpt, g.helper, g.telegram, g.email, g.reachMe, g.updates(), g.io, dev.locus.core.data.store.StoreBuild(),
        ),
    )

    private fun show(content: @Composable () -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false, content = content) } }
    }

    /** Where what [matcher] finds is on screen, top first; what is scrolled away has no size. */
    private fun onScreen(matcher: SemanticsMatcher) = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false)
        .map { it.boundsInRoot }.filter { !it.isEmpty }.sortedBy { it.top }

    private fun says(pattern: String) = SemanticsMatcher("says $pattern") { node ->
        val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        texts.any(Regex(pattern)::containsMatchIn)
    }

    private fun touch(at: Offset) {
        compose.onNode(isRoot()).performTouchInput { click(at) }
        compose.waitForIdle()
    }

    private fun waitFor(pattern: String, scroll: Boolean = false) = compose.waitUntil(pattern, WAIT_MILLIS) {
        onScreen(says(pattern)).isNotEmpty().also { found ->
            if (!found && scroll) compose.onNode(isRoot()).performTouchInput { swipe(Offset(centerX, height * 0.7f), Offset(centerX, height * 0.4f), durationMillis = 400) }
        }
    }

    private fun tap(pattern: String, scroll: Boolean = false) {
        waitFor(pattern, scroll)
        touch(onScreen(says(pattern)).first().center)
    }

    /** Types into the [index]th field, letter by letter into whatever has the focus, as a keyboard does. */
    private fun fill(index: Int, text: String) {
        touch(onScreen(hasSetTextAction())[index].center)
        text.forEach { compose.onNode(isFocused() and hasSetTextAction(), useUnmergedTree = true).performTextInput(it.toString()) }
        compose.waitForIdle()
    }

    @Test
    fun `setup with a model server of one's own ends in a chat`() {
        val g = TestGraph(scope)
        g.http = { respond("""{"object":"list","data":[{"id":"$MODEL","object":"model"}]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        val vm = vm(g)
        val finished = mutableListOf<String?>()
        show { OnboardingRoute(onFinish = { finished += it }, onExit = {}, viewModel = vm) }
        tap("^Get started$")
        tap("^I understand that what I ask", scroll = true)
        tap("^Continue$")
        tap("^Custom$", scroll = true)
        waitFor("^API key$")
        fill(0, ADDRESS)
        fill(1, KEY)
        fill(2, MODEL)
        assertEquals(listOf(ADDRESS, KEY, MODEL), vm.provider?.run { listOf(baseUrl, key, model) })
        tap("^Save and use$", scroll = true)
        waitFor("^Quick start$")
        compose.waitUntil("checked", WAIT_MILLIS) { vm.modelCheck != null }
        assertEquals(ModelCheck.Connected, vm.modelCheck)
        tap("^Quick start$")
        compose.waitUntil("finished", WAIT_MILLIS) { finished.isNotEmpty() }
        assertNotNull(finished.single())
    }

    @Test
    fun `the agent's identity page asks how it should talk`() {
        val vm = vm(TestGraph(scope))
        show { PersonaRoute(onBack = {}, viewModel = vm) }
        waitFor("^How should it talk[?]$", scroll = true)
    }

    private companion object {
        const val WAIT_MILLIS = 20_000L
        const val ADDRESS = "http://10.0.2.2:40123/v1"
        const val KEY = "sk-fake-update-test-4821"
        const val MODEL = "update-test-model"
    }
}
