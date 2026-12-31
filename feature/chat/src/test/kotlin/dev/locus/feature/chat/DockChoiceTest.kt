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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.ApprovalAnswer
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.ApprovalScope
import dev.locus.core.agent.RememberOffer
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.ToolRisk
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** How long to allow it can be chosen in the dock at every height and font size, and a wider yes counts only with the line that says what it allows in view. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1100dp-mdpi")
class DockChoiceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val calls = mutableListOf<Any>()
    private var height by mutableIntStateOf(800)
    private var request by mutableStateOf(request("0"))

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun request(id: String, scope: String = "npm test …") = ApprovalRequest(
        "c", id, "run_command", ToolRisk.EXECUTE, "Run: npm test", """{"command":"npm test"}""",
        remember = RememberOffer(ApprovalScope("run_command", ApprovalScopeKind.COMMAND, scope, scope), always = true), flags = emptySet(),
    )

    private fun show(font: Float, direction: LayoutDirection = LayoutDirection.Ltr) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, font), LocalLayoutDirection provides direction) {
                    LocusTheme(darkTheme = false) {
                        Box(Modifier.size(360.dp, height.dp), contentAlignment = Alignment.BottomCenter) {
                            ChatDockFrame(
                                follower = null, onJumpToLatest = {}, waiting = true, cards = {},
                                composer = { Box(Modifier.fillMaxWidth().height(130.dp)) { Text("Composer") } },
                                request = { DockApprovalCard(request, null, { _, yes -> calls += yes }, { _, answer -> calls += answer }, null, {}) },
                            )
                        }
                    }
                }
            }
        }
        still()
    }

    private fun still() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(700)
        compose.waitForIdle()
    }

    private fun count(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().size

    private fun scrollTo(text: String) = compose.onAllNodesWithText(text).onFirst().also { runCatching { it.performScrollTo() } }

    private fun choose(choice: String, large: Boolean) {
        if (large) {
            scrollTo("Once").performClick()
            still()
        }
        assertEquals(1, count(choice), "$choice at $height")
        scrollTo(choice).performClick()
        still()
    }

    /** The end of [line] is drawn, not scrolled away. */
    private fun inView(line: String): Boolean {
        val node = compose.onNodeWithText(line)
        val drawn = node.fetchSemanticsNode().boundsInRoot
        return drawn.height > 0 && drawn.bottom >= node.getUnclippedBoundsInRoot().bottom.value - 1
    }

    /** Deny, and Allow or what stands there until all was in view. */
    private fun answers() = listOf("Deny", if (count("Allow") == 1) "Allow" else "Show the rest").map { compose.onNodeWithText(it).getUnclippedBoundsInRoot() }

    private fun showRest(until: String) = repeat(30) {
        if (count(until) == 0 && count("Show the rest") > 0) {
            val button = scrollTo("Show the rest")
            still()
            // On the way to it the line may have come into view: then it is the answer already.
            if (count(until) == 0) button.performClick()
            still()
        }
    }

    private fun everyHeight(font: Float, lowest: Int, direction: LayoutDirection = LayoutDirection.Ltr) {
        show(font, direction)
        val choices = listOf(
            Triple("This chat", "Allow npm test … in this chat" to "Allow", ApprovalAnswer.ALLOW_FOR_CHAT),
            Triple("Always", "Always allow npm test …" to "Always allow", ApprovalAnswer.ALLOW_ALWAYS),
        )
        val wrong = mutableListOf<String>()
        for (h in 320..1000 step 20) for ((choice, words, answer) in choices) {
            val at = "$choice at $h dp, $font"
            height = h
            request = request("$h$choice")
            calls.clear()
            still()
            choose(choice, large = font >= 1.5f)
            val (line, button) = words
            assertEquals(1, count(line), at)
            showRest(until = button)
            scrollTo(button)
            // Over a composer of 130 dp a window of [lowest] leaves the card no height for both: the line was read on the way to the button.
            if (count(button) != 1) wrong += "$at: no way to say yes"
            else if (!inView(line) && h > lowest) wrong += "$at: its line isn't in view"
            else {
                still()
                compose.onNodeWithText(button).performClick()
                if (calls != listOf<Any>(answer)) wrong += "$at: $calls"
            }
        }
        assertEquals(emptyList(), wrong)
    }

    @Test fun `at 100 percent every height offers each choice`() = everyHeight(1f, lowest = 400)

    @Test fun `at 130 percent every height offers each choice`() = everyHeight(1.3f, lowest = 400)

    @Test fun `at 200 percent every height offers each choice`() = everyHeight(2f, lowest = 460)

    @Test fun `from right to left too`() = everyHeight(2f, lowest = 460, LayoutDirection.Rtl)

    @Test
    fun `opening the choices at 200 percent leaves Deny and Allow where they are`() {
        show(2f)
        for (h in 520..1000 step 40) {
            height = h
            request = request("open$h")
            still()
            val before = answers()
            scrollTo("Once").performClick()
            still()
            assertEquals(before, answers(), "$h dp")
            compose.onNodeWithText("This chat").assertIsDisplayed()
        }
    }

    @Test
    fun `a wider yes isn't offered while its line is out of view`() {
        show(1f)
        val long = "python3 tools/deploy.py " + (1..12).joinToString(" ") { "--option-number-$it" } + " --production"
        for (scope in listOf("npm test …", long)) for (h in 420..620 step 20) {
            height = h
            request = request("line$h", scope)
            calls.clear()
            still()
            choose("Always", large = false)
            val line = "Always allow $scope"
            assertTrue(count("Always allow") == 0 || inView(line), "$h dp")
            // Back up to what is asked, which is allowed, but not with the line gone.
            compose.onAllNodes(hasScrollAction()).fetchSemanticsNodes().takeIf { it.isNotEmpty() }?.let { compose.onAllNodes(hasScrollAction()).onFirst().performTouchInput { swipeDown() } }
            still()
            assertTrue(count("Always allow") == 0 || inView(line), "$h dp, scrolled back")
            showRest(until = "Always allow")
            scrollTo("Always allow")
            assertTrue(count("Always allow") == 1 && inView(line), "$h dp, shown again")
            still()
            compose.onNodeWithText("Always allow").performClick()
            assertEquals(listOf<Any>(ApprovalAnswer.ALLOW_ALWAYS), calls, "$h dp")
        }
    }
}
