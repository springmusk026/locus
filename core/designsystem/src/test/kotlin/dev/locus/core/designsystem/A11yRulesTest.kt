package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.screenshot.A11yRules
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
 * The render guard's accessibility rules (issue #665) on small layouts: what each one flags, and that a
 * labelled 48dp icon button passes all of them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class A11yRulesTest {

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

    /** The rules each finding in [content] broke, sorted. */
    private fun rulesBrokenBy(content: @Composable () -> Unit): List<String> {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            // Inset from the window's edges: a control touching them counts as cut by the render (A11yRules).
            it.setContent { LocusTheme(darkTheme = false) { Box(Modifier.fillMaxSize().padding(16.dp)) { content() } } }
        }
        compose.waitForIdle()
        return A11yRules.inspect("test", compose.onRoot().fetchSemanticsNode()).map { it.rule }.sorted()
    }

    @Test
    fun `a 32dp clickable box is too small to hit`() {
        // An icon, not text: text cut short by a box this small reads as a render cut off, which the rule leaves out.
        val rules = rulesBrokenBy { Box(Modifier.size(32.dp).clickable {}) { Icon(LocusIcons.Close, contentDescription = "Close") } }
        assertEquals(listOf(A11yRules.TOUCH_TARGET), rules)
    }

    @Test
    fun `a clickable icon without a content description has nothing to read out`() {
        val rules = rulesBrokenBy {
            Box(Modifier.size(48.dp).clickable {}) { Icon(LocusIcons.Close, contentDescription = null) }
        }
        assertEquals(listOf(A11yRules.UNLABELED), rules)
    }

    @Test
    fun `a clickable inside a clickable of the same size is read twice`() {
        val rules = rulesBrokenBy {
            Box(Modifier.fillMaxWidth().size(56.dp).clickable {}) {
                Box(Modifier.fillMaxWidth().size(56.dp).clickable {}) { Text("Open the file") }
            }
        }
        // The outer one is a stop of its own with nothing to read: the inner clickable keeps the text.
        assertEquals(listOf(A11yRules.DUPLICATE_BOUNDS, A11yRules.UNLABELED), rules)
    }

    @Test
    fun `labelled 48dp controls are clean`() {
        val rules = rulesBrokenBy {
            Column {
                IconButton(onClick = {}) { Icon(LocusIcons.Close, contentDescription = "Close") }
                CompactIconButton(LocusIcons.Copy, "Copy reply", {})
                // 40dp halves in the 48dp row the button reserves around them.
                LocusSplitButton("Allow", {}, "More ways to allow", items = listOf(SplitButtonItem(AnnotatedString("Allow in this chat"), {})))
                Segmented(listOf("Day", "Week"), selected = 0, onSelect = {}, modifier = Modifier.width(200.dp))
                ListRow("Open the file", onClick = {})
            }
        }
        assertEquals(emptyList(), rules)
    }
}
