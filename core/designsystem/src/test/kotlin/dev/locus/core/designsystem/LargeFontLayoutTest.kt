package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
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
import kotlin.test.assertTrue

/**
 * Shared components at a large font and on a narrow phone (docs/design/ui-audit-2026-12.md): a section's
 * action is a full touch target, a banner's actions wrap instead of squeezing, and a sheet's header
 * action moves under its title and subtitle.
 */
@RunWith(RobolectricTestRunner::class)
// Native graphics, so text has its real width (the legacy mode measures it as nothing).
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class LargeFontLayoutTest {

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
        RuntimeEnvironment.setFontScale(1f)
    }

    private fun show(fontScale: Float = 1f, content: @Composable () -> Unit) {
        RuntimeEnvironment.setFontScale(fontScale)
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { content() } }
        }
        compose.waitForIdle()
    }

    @Test
    fun `a section label's action is a full touch target`() {
        show { SectionLabel("Your models", action = "Edit", onAction = {}) }
        val size = compose.onNodeWithText("Edit").fetchClickableBounds()
        assertTrue(size.height >= Sizes.touchTarget && size.width >= Sizes.touchTarget, "Edit is $size")
    }

    @Test
    fun `a banner's actions wrap at 200 percent font instead of squeezing`() {
        show(fontScale = 2f) {
            Banner("The list couldn't load.", Tone.Caution, Modifier.width(320.dp), actionsBelow = true) {
                TextButton(onClick = {}) { Text("Open settings") }
                TextButton(onClick = {}) { Text("Try again") }
            }
        }
        val first = compose.onNodeWithText("Open settings").getUnclippedBoundsInRoot()
        val second = compose.onNodeWithText("Try again").getUnclippedBoundsInRoot()
        // Squeezed side by side, "Try again" broke a letter or two a line; wrapped, it starts under the first.
        assertTrue(second.top >= first.bottom, "Try again at ${second.top}, first ends at ${first.bottom}")
    }

    @Test
    fun `a sheet's action moves under a short subtitle at a large font`() {
        show(fontScale = 2f) {
            LocusSheet(title = "Telegram", subtitle = "Messages from your bot", action = "Save", onAction = {}, onDismiss = {}) {
                Column { Text("Body") }
            }
        }
        val subtitle = compose.onNodeWithText("Messages from your bot").getUnclippedBoundsInRoot()
        val action = compose.onNodeWithText("Save").getUnclippedBoundsInRoot()
        assertTrue(action.top >= subtitle.bottom, "Save at ${action.top}, subtitle ends at ${subtitle.bottom}")
    }

    /** The bounds of the clickable node that holds this text (the text merges into it). */
    private fun androidx.compose.ui.test.SemanticsNodeInteraction.fetchClickableBounds(): androidx.compose.ui.unit.DpSize {
        val bounds = getUnclippedBoundsInRoot()
        return androidx.compose.ui.unit.DpSize(bounds.width, bounds.height)
    }
}
