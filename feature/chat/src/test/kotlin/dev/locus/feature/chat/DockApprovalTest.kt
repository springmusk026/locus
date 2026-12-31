package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.ApprovalScope
import dev.locus.core.agent.RememberOffer
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.ToolRisk
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The chat's dock keeps an approval's answers in view, whatever it asks (docs/design/approvals-waiting.md, "What the card says"). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h900dp-mdpi")
class DockApprovalTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private val script = (1..60).joinToString("\n") { "echo step $it" }

    private fun show(height: Int, font: Float, command: String = script, remember: RememberOffer? = null, cards: Int = 12, width: Int = 360) {
        val request = ApprovalRequest("c", "call", "run_command", ToolRisk.EXECUTE, "Run a script", """{"command":${kotlinx.serialization.json.JsonPrimitive(command)}}""", remember = remember)
        val content = @Composable {
            CompositionLocalProvider(LocalDensity provides Density(1f, font)) {
                LocusTheme(darkTheme = false) {
                    Box(Modifier.size(width.dp, height.dp), contentAlignment = Alignment.BottomCenter) {
                        ChatDockFrame(
                            follower = null, onJumpToLatest = {}, waiting = true,
                            cards = { repeat(cards) { Text("Another card $it") } },
                            composer = { Box(Modifier.fillMaxWidth().height(130.dp)) { Text("Composer") } },
                            request = { DockApprovalCard(request, null, { _, _ -> }, { _, _ -> }, null, {}) },
                        )
                    }
                }
            }
        }
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent(content = content) }
        compose.waitForIdle()
    }

    private fun answersInView() = inView("Deny", "Show the rest")

    @Test
    fun `a long script leaves Deny and the next step in view, with Details open too`() {
        show(height = 800, font = 1f)
        answersInView()
        compose.onNodeWithText("Details").performClick()
        compose.waitForIdle()
        answersInView()
    }

    @Test
    fun `in the height a keyboard leaves`() {
        show(height = 480, font = 1f)
        answersInView()
    }

    @Test
    fun `at a 200 percent font`() {
        show(height = 800, font = 2f)
        answersInView()
    }

    @Test
    fun `over a keyboard the command, the choice, Deny and Allow are in view, with Details open too`() {
        show(height = 540 + BARS, font = 1f, command = "npm test", remember = offer, cards = 0)
        inView("npm test", "Once", "This chat", "Always", "Deny", "Allow")
        compose.onNodeWithText("Details").performClick()
        compose.waitForIdle()
        inView("npm test", "Once", "This chat", "Always", "Deny", "Allow")
    }

    @Test
    fun `where the choice has no height too, it scrolls with the request and Deny stays`() {
        show(height = 380 + BARS, font = 1f, command = "npm test", remember = offer, cards = 0)
        inView("npm test", "Deny")
        compose.onNodeWithText("Always").performScrollTo().performClick()
        compose.waitForIdle()
        // What it would allow comes into view with it.
        inView("Always allow npm test …", "Deny")
    }

    /** The height a 320dp wide phone has over its open keyboard, as GitHub's emulator does. */
    @Test
    fun `on the smallest phone a few taps on Show the rest bring Allow`() {
        show(height = 370 + BARS, font = 1f, command = (1..6).joinToString("\n") { "echo step $it" }, remember = offer, cards = 0, width = 320)
        var taps = 0
        while (compose.onAllNodesWithText("Allow").fetchSemanticsNodes().isEmpty()) {
            assertTrue(++taps <= MOST_TAPS, "No Allow after $MOST_TAPS taps")
            compose.onNodeWithText("Show the rest").performClick()
            // A person's pause: Allow comes half a second after the last part.
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
        }
        assertTrue(taps > 0, "All of it was in view at once")
        inView("Deny", "Allow")
    }

    private companion object {
        const val MOST_TAPS = 8

        /** The window's own status and navigation bar, which the dock keeps free. */
        const val BARS = 56
    }

    private val offer = RememberOffer(ApprovalScope("run_command", ApprovalScopeKind.COMMAND, "npm test", "npm test …"), always = true)

    private fun inView(vararg texts: String) {
        val composer = compose.onNodeWithText("Composer").getUnclippedBoundsInRoot().top
        texts.forEach {
            compose.onNodeWithText(it).assertIsDisplayed()
            val bottom = compose.onNodeWithText(it).getUnclippedBoundsInRoot().bottom
            assertTrue(bottom <= composer, "$it ends at $bottom, the composer starts at $composer")
        }
    }
}
