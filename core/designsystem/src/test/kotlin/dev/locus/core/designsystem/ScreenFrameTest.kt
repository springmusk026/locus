package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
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

/** What a screen gives TalkBack and a keyboard: its name as it opens, and a way out of every text field that holds prose. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ScreenFrameTest {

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

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false, content = content) } }
        compose.waitForIdle()
    }

    private fun pane(title: String) = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, title))

    @Test
    fun `a screen says its name as it opens`() {
        show { LocusScreen(title = "Files") {} }
        pane("Files").assertExists()
    }

    @Test
    fun `so does one with a top bar of its own`() {
        show { LocusScreen(title = "Browser", topBar = { Text("a toolbar") }) {} }
        pane("Browser").assertExists()
    }

    @Test
    fun `a screen that renames itself can keep the name it opened with, and has none while it has no name`() {
        var title by mutableStateOf("")
        var opensAs by mutableStateOf("")
        show { LocusScreen(title = title, opensAs = opensAs) {} }
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.PaneTitle)).assertDoesNotExist()
        scenario!!.onActivity { title = "New chat"; opensAs = "New chat" }
        compose.waitForIdle()
        scenario!!.onActivity { title = "A trip to Lisbon" }
        compose.waitForIdle()
        pane("New chat").assertExists()
        pane("A trip to Lisbon").assertDoesNotExist()
    }

    private var text by mutableStateOf("Reply briefly")

    /** A button, [field] and another button; focus starts in the field. */
    private fun between(field: @Composable (Modifier) -> Unit) {
        show {
            Column {
                Button(onClick = {}, Modifier.testTag("before")) { Text("Before") }
                field(Modifier.testTag("field"))
                Button(onClick = {}, Modifier.testTag("after")) { Text("After") }
            }
        }
        compose.onNodeWithTag("field").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.waitForIdle()
        compose.onNodeWithTag("field").assertIsFocused()
    }

    private fun tabGoesOn() {
        compose.onNodeWithTag("field").performKeyInput { pressKey(Key.Tab) }
        compose.waitForIdle()
        assertEquals("Reply briefly", text)
        compose.onNodeWithTag("after").assertIsFocused()
    }

    @Test
    fun `Tab leaves a text area`() {
        between { TextArea(text, { text = it }, it) }
        tabGoesOn()
    }

    @Test
    fun `Tab leaves a prompt in the mono font`() {
        between { TextArea(text, { text = it }, it, mono = true) }
        tabGoesOn()
    }

    @Test
    fun `Tab leaves a prose field of several lines`() {
        between { ProseField(text, { text = it }, it, minLines = 3) }
        tabGoesOn()
    }

    @Test
    fun `Shift and Tab goes back`() {
        between { TextArea(text, { text = it }, it) }
        compose.onNodeWithTag("field").performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        compose.waitForIdle()
        assertEquals("Reply briefly", text)
        compose.onNodeWithTag("before").assertIsFocused()
    }

    @Test
    fun `a field for code keeps its tab`() {
        between { TextArea(text, { text = it }, it, mono = true, keepsTab = true) }
        compose.onNodeWithTag("field").performKeyInput { pressKey(Key.Tab) }
        compose.waitForIdle()
        assertEquals(1, text.count { it == '\t' })
        compose.onNodeWithTag("after").assertIsNotFocused()
    }

    @Test
    fun `the line under a title without a back button keeps its room beside three actions`() {
        var width by mutableIntStateOf(0)
        var back by mutableStateOf(false)
        show {
            LocusTopBar(
                "Locus",
                onBack = if (back) ({}) else null,
                status = { Box(Modifier.fillMaxWidth().onSizeChanged { width = it.width }) },
                actions = { repeat(3) { IconButton(onClick = {}) { Icon(LocusIcons.Search, contentDescription = null) } } },
            )
        }
        // 360dp less three buttons of 48dp and the bar's own paddings of 4dp: "1 action needs your approval" fits on one line.
        assertEquals(200, width)
        back = true
        compose.waitForIdle()
        assertEquals(152, width)
    }
}
