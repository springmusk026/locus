package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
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
import kotlin.test.assertTrue

/** What the joined look's parts do (docs/design/design-system.md, "Look C parts"): taps, TalkBack, a large font and the folding title. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // Real text sizes.
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class LookPartsTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val calls = mutableListOf<String>()

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(fontScale: Float = 1f, content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) { LocusTheme(darkTheme = false, content = content) } }
        }
        compose.waitForIdle()
    }

    private fun backArrow() = compose.onNodeWithContentDescription("Back").getUnclippedBoundsInRoot()

    private fun bounds(text: String) = compose.onNodeWithText(text).getUnclippedBoundsInRoot()

    @Test
    fun `every part is a labelled target of 48dp`() {
        show {
            Box(Modifier.fillMaxSize().padding(16.dp)) {
                Column {
                    JoinedBar(listOf(JoinedDoor("Library", LocusIcons.Library, "Library") {}, JoinedDoor("Tasks", LocusIcons.Clock, "Tasks") {}))
                    JoinedButtons(ButtonSpec("Deny", {}), ButtonSpec("Allow", {}))
                    ChoiceRow("Theme", listOf("System", "Light", "Dark"), 0, {})
                    MainButton("New task", {})
                    JoinedList { piece { ListRow("Agent", onClick = {}) }; piece { ListRow("Voice", onClick = {}) } }
                }
            }
        }
        assertEquals(emptyList(), A11yRules.inspect("test", compose.onRoot().fetchSemanticsNode()).map { it.toString() })
    }

    @Test
    fun `two joined buttons are one row, the main one wider, and each does its own thing`() {
        show { JoinedButtons(ButtonSpec("Deny", { calls += "deny" }), ButtonSpec("Allow", { calls += "allow" })) }
        val (deny, allow) = bounds("Deny") to bounds("Allow")
        assertEquals(deny.top, allow.top)
        assertEquals(56.dp, allow.height)
        assertTrue(allow.width > deny.width)
        compose.onNodeWithText("Deny").performClick()
        compose.onNodeWithText("Allow").performClick()
        assertEquals(listOf("deny", "allow"), calls)
    }

    @Test
    fun `at a large font the main button comes first, unless both have to stay in view`() {
        var stack by mutableStateOf(true)
        show(fontScale = 2f) { if (stack) JoinedButtons(ButtonSpec("Deny", {}), ButtonSpec("Allow", {})) else JoinedButtons(ButtonSpec("Deny", {}), ButtonSpec("Allow", {}), stack = false) }
        assertTrue(bounds("Allow").bottom <= bounds("Deny").top)
        scenario!!.onActivity { stack = false }
        compose.waitForIdle()
        assertEquals(bounds("Allow").top, bounds("Deny").top)
    }

    @Test
    fun `a long press is a named action, and a busy button takes no taps`() {
        show {
            JoinedButtons(
                ButtonSpec("Deny", { calls += "deny" }, longClickLabel = "Deny with a reason", onLongClick = { calls += "reason" }),
                ButtonSpec("Allow", { calls += "allow" }, busy = true),
            )
        }
        assertEquals("Deny with a reason", compose.onNodeWithText("Deny").fetchSemanticsNode().config[SemanticsActions.OnLongClick].label)
        compose.onNodeWithText("Deny").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Allow").assertIsNotEnabled()
        assertEquals(listOf("reason"), calls)
    }

    @Test
    fun `a choice is a radio button that says it is selected`() {
        var chosen by mutableIntStateOf(0)
        show { ChoiceRow("Allow git push", listOf("Once", "This chat", "Always"), chosen, { chosen = it }) }
        compose.onNodeWithText("Once").assertIsSelected()
        assertEquals(Role.RadioButton, compose.onNodeWithText("Always").fetchSemanticsNode().config[SemanticsProperties.Role])
        compose.onNodeWithText("Always").performClick()
        compose.waitForIdle()
        assertEquals(2, chosen)
        compose.onNodeWithText("Always").assertIsSelected()
        // The chosen one stays chosen: a second tap isn't "off".
        compose.onNodeWithText("Always").performClick()
        assertEquals(2, chosen)
    }

    @Test
    fun `at a large font a choice is one row that opens and closes again`() {
        var chosen by mutableIntStateOf(0)
        show(fontScale = 2f) { ChoiceRow("Allow git push", listOf("Once", "This chat", "Always"), chosen, { chosen = it }) }
        compose.onNodeWithText("Always").assertDoesNotExist()
        compose.onNodeWithContentDescription("Allow git push, Once").assertHasClickAction().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Always").performClick()
        compose.waitForIdle()
        assertEquals(2, chosen)
        compose.onNodeWithText("This chat").assertDoesNotExist()
        compose.onNodeWithContentDescription("Allow git push, Always").assertExists()
    }

    /** Three tabs, the second of which needs the user; [names] may be longer than the window. */
    private fun showTabs(fontScale: Float = 1f, names: List<String> = listOf("Memory", "Skills", "Prompts"), chosen: () -> Int, onSelect: (Int) -> Unit) = show(fontScale) {
        val icons = listOf(LocusIcons.Note, LocusIcons.Library, LocusIcons.Prompt)
        JoinedBar(names.mapIndexed { i, name -> JoinedDoor(name, icons[i], if (i == 1) "$name, 2 need you" else name, attention = i == 1) { onSelect(i) } }, selected = chosen(), label = "Show")
    }

    @Test
    fun `a bar with an open door is tabs, which say what is open and what needs the user`() {
        var chosen by mutableIntStateOf(0)
        showTabs(chosen = { chosen }) { chosen = it; calls += "$it" }
        compose.onNodeWithText("Memory").assertIsSelected()
        assertEquals(Role.Tab, compose.onNodeWithText("Prompts").fetchSemanticsNode().config[SemanticsProperties.Role])
        compose.onNodeWithContentDescription("Skills, 2 need you").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Skills").assertIsSelected()
        compose.onNodeWithText("Memory").assertIsNotSelected()
        // The open one doesn't open again.
        compose.onNodeWithText("Skills").performClick()
        assertEquals(listOf("1"), calls)
        assertEquals(360.dp, bounds("Memory").width + bounds("Skills").width + bounds("Prompts").width + 4.dp)
        assertEquals(emptyList(), A11yRules.inspect("test", compose.onRoot().fetchSemanticsNode()).map { it.toString() })
    }

    @Test
    fun `tabs with names wider than the window are whole, and scroll`() {
        val names = listOf("Erinnerungen und Notizen", "Fähigkeiten und Abläufe", "Gespeicherte Vorlagen")
        showTabs(names = names, chosen = { 0 }) { calls += "$it" }
        names.forEach { name ->
            val text = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(name, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(text)
            assertTrue(text.single().run { size.width >= multiParagraph.maxIntrinsicWidth }, name)
        }
        compose.onNodeWithText(names.last()).performScrollTo().assertIsDisplayed().performClick()
        assertEquals(listOf("2"), calls)
    }

    @Test
    fun `at a large font the tabs are one row that names the open one and opens the others`() {
        var chosen by mutableIntStateOf(0)
        showTabs(fontScale = 2f, chosen = { chosen }) { chosen = it }
        compose.onNodeWithText("Prompts").assertDoesNotExist()
        compose.onNodeWithContentDescription("Show, Memory").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Skills, 2 need you").performClick()
        compose.waitForIdle()
        assertEquals(1, chosen)
        compose.onNodeWithContentDescription("Show, Skills").assertExists()
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-land-mdpi")
    fun `in a short window a tab is its name alone`() {
        showTabs(chosen = { 0 }) {}
        assertEquals(48.dp, bounds("Memory").height)
        compose.onNodeWithContentDescription("Skills, 2 need you").assertExists()
    }

    @Test
    fun `pieces that come and go stay one list`() {
        var more by mutableStateOf(false)
        show { JoinedList { piece { ListRow("Agent") }; if (more) piece { ListRow("Voice") } } }
        scenario!!.onActivity { more = true }
        compose.waitForIdle()
        compose.onAllNodesWithText("Agent").assertCountEquals(1)
        assertTrue(bounds("Voice").top > bounds("Agent").bottom)
        scenario!!.onActivity { more = false }
        compose.waitForIdle()
        compose.onNodeWithText("Voice").assertDoesNotExist()
    }

    @Test
    fun `a state's header is a heading`() {
        show { StateSurface(Tone.Critical) { StateHeader("Backup watch", Tone.Critical, label = "Failed 20 min ago", icon = LocusIcons.Alert) } }
        compose.onNode(isHeading() and hasText("Backup watch")).assertExists()
    }

    @Test
    fun `the large title folds into the bar as the page scrolls, and is one heading`() {
        show {
            LocusListScreen("Scheduled tasks", onBack = {}, largeTitle = true) { joinedItems((1..40).toList(), key = { it }) { ListRow("Task $it") } }
        }
        val headings = SemanticsMatcher("a heading") { SemanticsProperties.Heading in it.config }
        val open = compose.onNode(headings).getUnclippedBoundsInRoot()
        assertTrue(open.top >= backArrow().bottom, "under the back arrow: $open")
        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp() }
        compose.waitForIdle()
        val folded = compose.onNode(headings).getUnclippedBoundsInRoot()
        assertTrue(folded.top >= backArrow().top && folded.bottom <= backArrow().bottom, "beside the back arrow: $folded")
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-land-mdpi")
    fun `a short window keeps the small title`() {
        show { LocusListScreen("Scheduled tasks", onBack = {}, largeTitle = true) { joinedItems((1..40).toList(), key = { it }) { ListRow("Task $it") } } }
        assertTrue(compose.onNode(isHeading()).getUnclippedBoundsInRoot().bottom <= backArrow().bottom)
    }

    /** Dragging [page] up reaches its [last] row: a bar that takes the drag itself would keep it out of sight. */
    private fun assertDragReaches(last: String, page: @Composable () -> Unit) {
        show(content = page)
        compose.onAllNodesWithText(last).assertCountEquals(0)
        repeat(6) { compose.onRoot().performTouchInput { swipeUp() } }
        compose.waitForIdle()
        compose.onNodeWithText(last).assertIsDisplayed()
    }

    @Test
    fun `a list page with a large title and no back arrow scrolls`() = assertDragReaches("Row 40") {
        LocusListScreen("Locus", largeTitle = true) { joinedItems((1..40).toList(), key = { it }) { ListRow("Row $it") } }
    }

    @Test
    fun `a page of its own with a large title and no back arrow scrolls`() = assertDragReaches("Row 40") {
        LocusScreen("Locus", largeTitle = true) { bars -> LazyColumn(contentPadding = bars) { items(40) { ListRow("Row ${it + 1}") } } }
    }

    @Test
    fun `a list page with a large title and a back arrow scrolls`() = assertDragReaches("Row 40") {
        LocusListScreen("Tasks", onBack = {}, largeTitle = true) { joinedItems((1..40).toList(), key = { it }) { ListRow("Row $it") } }
    }

    @Test
    fun `a tile's text has a second line, and two tiles side by side stay the same height`() {
        show {
            Row(Modifier.width(328.dp).height(IntrinsicSize.Min)) {
                StateTile("Backup", "Reading", Tone.Neutral, {}, Modifier.weight(1f).fillMaxHeight()) { WorkingMark() }
                StateTile("Morgennachrichten", "Ejecutando un comando", Tone.Live, {}, Modifier.weight(1f).fillMaxHeight()) { WorkingMark() }
            }
        }
        val text = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Ejecutando un comando", useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(text)
        assertEquals(2 to false, text.single().lineCount to text.single().hasVisualOverflow)
        assertEquals(bounds("Backup").height, bounds("Morgennachrichten").height)
    }

    /** A list of [rows], each [high], as [rememberSteadyListState] keeps it. */
    private fun showRows(high: Dp = 100.dp, rows: () -> List<String>): () -> LazyListState {
        lateinit var state: LazyListState
        show {
            val now = rows()
            state = rememberSteadyListState(now)
            LazyColumn(Modifier.height(400.dp), state) { items(now, key = { it }) { Text(it, Modifier.height(high)) } }
        }
        return { state }
    }

    private fun scrollTo(state: LazyListState, index: Int, offset: Int = 0) {
        scenario!!.onActivity { state.requestScrollToItem(index, offset) }
        compose.waitForIdle()
    }

    private fun shown(state: LazyListState) = state.layoutInfo.visibleItemsInfo.map { it.key to it.offset }

    @Test
    fun `at its top a list stays at its top when the first row moves down`() {
        var rows by mutableStateOf(('a'..'z').map { "$it" })
        val state = showRows { rows }
        rows = rows - "a" + "a"
        compose.waitForIdle()
        assertEquals("b" to 0, shown(state()).first())
        rows = listOf("new") + rows
        compose.waitForIdle()
        assertEquals("new" to 0, shown(state()).first())
    }

    @Test
    fun `scrolled down, the other rows stay where they are when the first one in sight moves away`() {
        var rows by mutableStateOf(('a'..'z').map { "$it" })
        val state = showRows { rows }
        scrollTo(state(), 10, 30)
        val before = shown(state()).toMap()
        rows = rows - "k" + "k" // Down.
        compose.waitForIdle()
        assertEquals(before["l"], shown(state()).toMap()["l"])
        rows = listOf("l") + (rows - "l") // Up, out of sight.
        compose.waitForIdle()
        assertEquals(before["m"], shown(state()).toMap()["m"])
        rows = rows - "a"
        compose.waitForIdle()
        assertEquals(before["m"], shown(state()).toMap()["m"])
    }

    @Test
    fun `one row filling the list doesn't take its neighbour along`() {
        var rows by mutableStateOf(('a'..'f').map { "$it" })
        val state = showRows(high = 350.dp) { rows }
        scrollTo(state(), 1)
        rows = rows - "b" + "b"
        compose.waitForIdle()
        assertEquals(350, shown(state()).toMap()["c"])
    }

    /** What the content shows, drawn into a picture (a dp is a pixel here). */
    private fun picture(): Bitmap {
        lateinit var shot: Bitmap
        scenario!!.onActivity {
            val view = it.findViewById<android.view.View>(android.R.id.content)
            shot = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { b -> view.draw(Canvas(b).apply { drawColor(Color.WHITE) }) }
        }
        return shot
    }

    @Test
    fun `the menu's dots are as wide as two of the set's lines`() {
        show { Icon(LocusIcons.More, "Menu", Modifier.size(240.dp)) } // Ten times its size: a unit is ten pixels.
        val across = picture().let { p -> (0 until 240).count { x -> Color.luminance(p.getPixel(x, 120)) < 0.5f } }
        assertTrue(across >= 34, "$across pixels wide")
    }

    @Test
    fun `the large title stands right under the bar`() {
        show { LocusListScreen("Scheduled tasks", onBack = {}, largeTitle = true) { joinedItems((1..4).toList(), key = { it }) { ListRow("Task $it") } } }
        val title = compose.onNode(isHeading()).getUnclippedBoundsInRoot()
        val bar = backArrow().bottom + Spacing.sm
        assertTrue(title.top - bar in 0.dp..4.dp, "the bar ends at $bar, the title starts at ${title.top}")
        val gap = bounds("Task 1").top - title.bottom // To the row's text, which starts 12 dp inside its piece.
        assertTrue(gap in 24.dp..32.dp, "$gap under the title")
    }

    @Test
    fun `a see-through bar is one colour from top to bottom`() {
        show {
            Column { BarChart(listOf(listOf(4f)), listOf(MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.series)), null, {}, "Tools") }
        }
        val p = picture()
        val colours = (0 until ChartSize.Regular.height.value.toInt()).map { p.getPixel(p.width / 2, it) }.toSet()
        assertEquals(1, colours.size, "$colours")
    }

    @Test
    fun `the user's own choice shows its icon's shape on the surface`() {
        show { StateSurface(Tone.Brand) { StateHeader("Claude Opus", Tone.Brand, icon = LocusIcons.Check) } }
        val p = picture()
        val y = Spacing.xl.value.toInt() + IconSize.hero.value.toInt() / 2
        val (surface, shape) = p.getPixel(4, y) to p.getPixel(Spacing.xl.value.toInt() + 8, y)
        val (light, dark) = listOf(surface, shape).map { Color.luminance(it) + 0.05f }.sortedDescending()
        assertTrue(light / dark >= 3f, "${light / dark}:1")
    }

    @Test
    fun `a banner is filled with its state`() {
        var fill = 0
        show {
            fill = Tone.Critical.fill().toArgb()
            Banner("Your key was rejected.", Tone.Critical, title = "Key rejected")
        }
        assertEquals(fill, picture().getPixel(180, 6))
    }
}
