package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.screenshot.FakeKeyboard
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The two panes on a tablet (docs/design/adaptive-layout.md): the soft keyboard lifts only the pane being typed in,
 * and the row of the item open beside the list is the one TalkBack calls selected.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w1280dp-h800dp-mdpi")
class ListDetailPanesTest {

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
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { content() } }
        }
        compose.waitForIdle()
    }

    /** A bar at the foot of a pane that keeps above the keyboard, as home's ask bar and a chat's dock do. */
    @Composable
    private fun PaneWithBar(tag: String, focus: FocusRequester) {
        Box(Modifier.fillMaxSize()) {
            BasicTextField("", {}, Modifier.align(Alignment.BottomCenter).fillMaxWidth().imePadding().height(40.dp).focusRequester(focus).testTag(tag))
        }
    }

    private fun bottomOf(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.bottom

    private fun paneBars(typingIn: ListDetailPane? = null): Pair<FocusRequester, FocusRequester> {
        val list = FocusRequester()
        val detail = FocusRequester()
        show {
            FakeKeyboard(300.dp)
            ListDetailPanes(list = { PaneWithBar("list", list) }, detail = { PaneWithBar("detail", detail) }, typingIn = typingIn)
        }
        return list to detail
    }

    @Test
    fun `the keyboard lifts the pane typed in, not the other`() {
        val (list, detail) = paneBars()
        val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot.bottom
        // Nothing has focus: neither pane is lifted.
        assertEquals(screen, bottomOf("list"))
        assertEquals(screen, bottomOf("detail"))

        compose.runOnIdle { detail.requestFocus() }
        compose.waitForIdle()
        assertEquals(screen - 300f, bottomOf("detail"))
        assertEquals(screen, bottomOf("list"))

        compose.runOnIdle { list.requestFocus() }
        compose.waitForIdle()
        assertEquals(screen - 300f, bottomOf("list"))
        assertEquals(screen, bottomOf("detail"))
    }

    @Test
    fun `screenshots say which pane is typed in, and the keyboard lifts that one`() {
        paneBars(typingIn = ListDetailPane.Detail)
        val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot.bottom
        assertEquals(screen - 300f, bottomOf("detail"))
        assertEquals(screen, bottomOf("list"))
    }

    @Test
    fun `only the row open beside the list is selected`() {
        show {
            JoinedList {
                piece { ListRow(title = "Fix checkout tests", onClick = {}, selected = true) }
                piece { ListRow(title = "Plan a 3-day trip to Lisbon", onClick = {}) }
            }
        }
        val open = compose.onNodeWithText("Fix checkout tests", useUnmergedTree = false).fetchSemanticsNode()
        assertEquals(true, open.config.getOrNull(SemanticsProperties.Selected))
        // The other rows carry no selected state at all, so TalkBack reads them as before.
        val other = compose.onNodeWithText("Plan a 3-day trip to Lisbon").fetchSemanticsNode()
        assertNull(other.config.getOrNull(SemanticsProperties.Selected))
    }
}
