package dev.locus.feature.chat.agents

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.designsystem.LocusTheme
import dev.locus.feature.chat.ChatDockFrame
import kotlin.test.assertEquals
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A coding agent's request in a low window: its title is there to read before its answers, and the yes can be reached. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1100dp-mdpi")
class PermissionHeightsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val calls = mutableListOf<String?>()
    private var height by mutableIntStateOf(800)
    private var permission by mutableStateOf(permission(0))

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun permission(id: Long) = ExternalPermission(
        id,
        AcpToolCall("t$id", "npm install", AcpToolKind.EXECUTE, input = """{"command":"npm install","description":"Install the packages afresh","cwd":"/workspace/shop"}"""),
        listOf(
            AcpPermissionOption("allow", "Allow", AcpOptionKind.ALLOW_ONCE),
            AcpPermissionOption("always", "Always allow", AcpOptionKind.ALLOW_ALWAYS),
            AcpPermissionOption("reject", "Reject", AcpOptionKind.REJECT_ONCE),
        ),
    )

    private fun show(font: Float, composer: Int) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, font)) {
                    LocusTheme(darkTheme = false) {
                        Box(Modifier.size(360.dp, height.dp), contentAlignment = Alignment.BottomCenter) {
                            ChatDockFrame(
                                follower = null, onJumpToLatest = {}, waiting = true, cards = {},
                                composer = { Box(Modifier.fillMaxWidth().height(composer.dp)) },
                                request = { PermissionCard(permission, "Claude", pinned = true) { _, option -> calls += option } },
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

    private fun everyHeight(font: Float, composer: Int, line: Int) {
        show(font, composer)
        val wrong = mutableListOf<String>()
        for (h in 440..800 step 20) {
            height = h
            permission = permission(h.toLong())
            calls.clear()
            still()
            val title = compose.onNodeWithText("Claude wants to run a command").fetchSemanticsNode().boundsInRoot.height
            if (title < line) wrong += "$h dp: $title of the title is drawn"
            repeat(30) {
                if (compose.onAllNodesWithText("Show the rest").fetchSemanticsNodes().isNotEmpty()) {
                    compose.onNodeWithText("Show the rest").performClick()
                    still()
                }
            }
            val yes = compose.onAllNodesWithText("Allow")
            // At a large font the choice has a line of the same word over it; the answer is the last.
            val allow = yes[yes.fetchSemanticsNodes().lastIndex]
            runCatching { allow.performScrollTo() }
            still()
            allow.performClick()
            if (calls != listOf<String?>("allow")) wrong += "$h dp: $calls"
        }
        assertEquals(emptyList(), wrong)
    }

    @Test fun `at 100 percent every height shows what is asked and takes a yes`() = everyHeight(1f, composer = 130, line = 20)

    @Test fun `at 200 percent every height shows what is asked and takes a yes`() = everyHeight(2f, composer = 160, line = 30)
}
