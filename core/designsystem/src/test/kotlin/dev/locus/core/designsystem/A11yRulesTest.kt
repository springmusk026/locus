package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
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
import org.robolectric.annotation.GraphicsMode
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

    /**
     * The rules each finding in [content] broke, sorted. [inset]: away from the window's edges, where a
     * control the window squeezed is left out (TouchArea.squeezedByWindow); false draws up to them.
     */
    private fun rulesBrokenBy(inset: Boolean = true, content: @Composable () -> Unit): List<String> {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { Box(Modifier.fillMaxSize().padding(if (inset) 16.dp else 0.dp)) { content() } } }
        }
        compose.waitForIdle()
        return A11yRules.inspect("test", compose.onRoot().fetchSemanticsNode()).map { it.rule }.sorted()
    }

    @Test
    fun `a 32dp clickable box is too small to hit`() {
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

    @Test
    fun `a 32dp clickable at the window's edge is still too small`() {
        // It reaches the bottom and right edges, but at its own size: the window didn't squeeze it.
        val rules = rulesBrokenBy(inset = false) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomEnd) {
                Box(Modifier.size(32.dp).clickable {}) { Icon(LocusIcons.Close, contentDescription = "Close") }
            }
        }
        assertEquals(listOf(A11yRules.TOUCH_TARGET), rules)
    }

    @Test
    fun `a 32dp clickable whose text it cuts off is still too small`() {
        val rules = rulesBrokenBy {
            Box(Modifier.width(200.dp).height(32.dp).clickable {}) { Text(TWO_LINES, overflow = TextOverflow.Clip) }
        }
        assertEquals(listOf(A11yRules.TOUCH_TARGET), rules)
    }

    @Test
    fun `a 32dp clickable whose text it cuts off at the window's edge is still too small`() {
        // Its text ran out of height, but in a box of the control's own size, not one the window squeezed.
        val rules = rulesBrokenBy(inset = false) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomStart) {
                Box(Modifier.width(200.dp).height(32.dp).clickable {}) { Text(TWO_LINES, overflow = TextOverflow.Clip) }
            }
        }
        assertEquals(listOf(A11yRules.TOUCH_TARGET), rules)
    }

    @Test
    fun `a row the render's window cuts short is left out`() {
        // The row asks for 56dp and gets the 20dp left at the bottom of the window: the render's doing, not the row's.
        val rules = rulesBrokenBy(inset = false) {
            BoxWithConstraints {
                val above = maxHeight - 20.dp
                Column(Modifier.fillMaxSize()) {
                    Spacer(Modifier.fillMaxWidth().height(above))
                    ListRow("Open the file", onClick = {})
                }
            }
        }
        assertEquals(emptyList(), rules)
    }

    @Test
    fun `padding around a 32dp clickable takes no taps`() {
        // The layout is 48dp, but taps land only in the clickable's 32dp.
        val rules = rulesBrokenBy {
            Box(Modifier.padding(8.dp).clickable {}.size(32.dp)) { Icon(LocusIcons.Close, contentDescription = "Close") }
        }
        assertEquals(listOf(A11yRules.TOUCH_TARGET), rules)
    }

    // Real text layout: a link's tap box is cut from the text's glyphs, which Robolectric's stand-in layout leaves empty.
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a link inside a paragraph is read and opened through it`() {
        val paragraph = buildAnnotatedString {
            append("Read the ")
            withLink(LinkAnnotation.Url("https://example.com/guide")) { append("setup guide") }
            append(" before you start.")
        }
        assertEquals(emptyList(), rulesBrokenBy { Text(paragraph) })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a text that is all link is a control of its own`() {
        val link = buildAnnotatedString { withLink(LinkAnnotation.Url("https://example.com/guide")) { append("Open the setup guide") } }
        // One line of text tall: under 48dp, and labelled by its text.
        assertEquals(listOf(A11yRules.TOUCH_TARGET), rulesBrokenBy { Text(link) })
    }

    private companion object {
        const val TWO_LINES = "Open the file\nin the editor"
    }
}
