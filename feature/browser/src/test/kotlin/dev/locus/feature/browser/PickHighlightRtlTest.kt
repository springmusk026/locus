package dev.locus.feature.browser

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.browser.PickedElement
import dev.locus.core.designsystem.LocusTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/**
 * The picked element's outline sits over the element on the page: the page measures from its top left and
 * doesn't mirror, so the outline is placed from the left in a right-to-left layout too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w400dp-h800dp-mdpi")
class PickHighlightRtlTest {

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

    private val element = PickedElement("e1", "button", "Reserve", "button", left = 0.1f, top = 0.2f, width = 0.25f, height = 0.1f)

    private fun show(direction: LayoutDirection) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    CompositionLocalProvider(LocalLayoutDirection provides direction) {
                        Box(Modifier.size(400.dp, 800.dp)) { PickOverlay(PickMode(selection = element), onTap = { _, _ -> }, onScroll = {}) }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `left to right, the outline is over the element`() {
        show(LayoutDirection.Ltr)
        val bounds = compose.onNodeWithTag(PICK_HIGHLIGHT_TAG).getBoundsInRoot()
        assertEquals(40f, bounds.left.value, 0.5f)
        assertEquals(160f, bounds.top.value, 0.5f)
    }

    @Test
    fun `right to left, the outline stays over the element, not mirrored`() {
        show(LayoutDirection.Rtl)
        val bounds = compose.onNodeWithTag(PICK_HIGHLIGHT_TAG).getBoundsInRoot()
        assertEquals(40f, bounds.left.value, 0.5f)
        assertEquals(140f, bounds.right.value, 0.5f)
        assertEquals(160f, bounds.top.value, 0.5f)
    }
}
