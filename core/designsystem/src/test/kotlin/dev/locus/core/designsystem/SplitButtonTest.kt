package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [LocusSplitButton]: two buttons for TalkBack and keyboards, a menu that says whether it's open, and a plain button without items. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class SplitButtonTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val log = mutableListOf<String>()

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { content() } }
        }
        compose.waitForIdle()
    }

    private val items = listOf(
        SplitButtonItem(AnnotatedString("Allow in this chat")) { log += "chat" },
        SplitButtonItem(AnnotatedString("Always allow npm test")) { log += "always" },
    )

    private fun splitButton(enabled: Boolean = true) = show {
        LocusSplitButton("Allow", { log += "allow" }, "More ways to allow", items = items, enabled = enabled)
    }

    @Test
    fun `both halves are 48dp buttons`() {
        splitButton()
        val allow = compose.onNodeWithText("Allow").assertHasClickAction()
        val chevron = compose.onNodeWithContentDescription("More ways to allow").assertHasClickAction()
        assertEquals(Role.Button, allow.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role))
        assertEquals(Role.Button, chevron.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role))
        listOf(allow, chevron).forEach { half ->
            val node = half.fetchSemanticsNode()
            val touch = with(node.layoutInfo.density) { node.touchBoundsInRoot.let { DpSize(it.width.toDp(), it.height.toDp()) } }
            assertTrue(touch.width >= Sizes.touchTarget && touch.height >= Sizes.touchTarget, "Touch target $touch")
        }
        // One control: the halves sit side by side, a hairline apart.
        val gap = chevron.getBoundsInRoot().left - allow.getBoundsInRoot().right
        assertEquals(Spacing.xxs, gap)
    }

    @Test
    fun `stretched, the label takes the width the chevron leaves`() {
        show { LocusSplitButton("Allow", {}, "More ways to allow", Modifier.fillMaxWidth(), items = items) }
        val allow = compose.onNodeWithText("Allow").getBoundsInRoot()
        val chevron = compose.onNodeWithContentDescription("More ways to allow").getBoundsInRoot()
        assertEquals(0.dp, allow.left)
        assertEquals(360.dp, chevron.right)
        assertEquals(Sizes.touchTarget, chevron.right - chevron.left)
    }

    @Test
    fun `the label runs the main action and leaves the menu closed`() {
        splitButton()
        compose.onNodeWithText("Allow").performClick()
        assertEquals(listOf("allow"), log)
        compose.onNodeWithText("Allow in this chat").assertDoesNotExist()
    }

    @Test
    fun `the chevron says whether its menu is open and offers expand or collapse`() {
        splitButton()
        val chevron = compose.onNodeWithContentDescription("More ways to allow")
        val closed = chevron.fetchSemanticsNode().config
        assertEquals("Collapsed", closed.getOrNull(SemanticsProperties.StateDescription))
        assertTrue(SemanticsActions.Expand in closed)
        chevron.performSemanticsAction(SemanticsActions.Expand)
        compose.waitForIdle()
        compose.onNodeWithText("Allow in this chat").assertExists()
        val open = compose.onNodeWithContentDescription("More ways to allow").fetchSemanticsNode().config
        assertEquals("Expanded", open.getOrNull(SemanticsProperties.StateDescription))
        assertTrue(SemanticsActions.Collapse in open)
        compose.onNodeWithContentDescription("More ways to allow").performSemanticsAction(SemanticsActions.Collapse)
        compose.waitForIdle()
        compose.onNodeWithText("Allow in this chat").assertDoesNotExist()
        assertEquals(emptyList(), log)
    }

    @Test
    fun `picking an item closes the menu and runs it`() {
        splitButton()
        compose.onNodeWithContentDescription("More ways to allow").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Always allow npm test").assertHasClickAction().performClick()
        compose.waitForIdle()
        assertEquals(listOf("always"), log)
        compose.onNodeWithText("Allow in this chat").assertDoesNotExist()
    }

    @Test
    fun `disabled, both halves are off and the menu can't open`() {
        splitButton(enabled = false)
        compose.onNodeWithText("Allow").assertIsNotEnabled()
        val chevron = compose.onNodeWithContentDescription("More ways to allow").assertIsNotEnabled()
        assertTrue(SemanticsActions.Expand !in chevron.fetchSemanticsNode().config)
        compose.onNodeWithText("Allow").performClick()
        chevron.performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Allow in this chat").assertDoesNotExist()
        assertEquals(emptyList(), log)
    }

    @Test
    fun `without items it is one plain button`() {
        show { LocusSplitButton("Approve", { log += "approve" }, "More ways to allow") }
        compose.onNodeWithText("Approve").assertIsEnabled().performClick()
        compose.onNodeWithContentDescription("More ways to allow").assertDoesNotExist()
        assertEquals(listOf("approve"), log)
    }
}
