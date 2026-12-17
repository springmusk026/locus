package dev.locus.feature.chat

import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.repository.TrackedChange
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
import kotlin.test.assertTrue

/** The changes card on screen: folding, the tap for the diff, the menu and TalkBack's actions per row. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ChangesCardUiTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val opened = mutableListOf<String>()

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
            it.setContent {
                LocusTheme(darkTheme = false) {
                    CompositionLocalProvider(LocalOpenWorkspaceFile provides { path -> opened += path }) { content() }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun change(n: Int, kind: TrackedChange.Kind = TrackedChange.Kind.MODIFIED, undone: Boolean = false, canUndo: Boolean = true) = TrackedChange(
        n.toLong(), "t1", "app/src/core/data/File$n.kt", kind, 10 + n, n, "@@ -1 +1 @@\n-a\n+b", binary = false, isDirectory = false,
        undone = undone, canUndo = canUndo,
    )

    private fun card(vararg files: TrackedChange) = ChatItem.Changes("t1:changes", "t1", files.toList())

    private fun row(n: Int) = compose.onNode(hasContentDescription("File$n.kt,", substring = true) and hasClickAction())

    @Test
    fun `twelve files show three and Show all, which opens and closes the rest`() {
        show { ChangesCard(card(*(1..12).map { change(it) }.toTypedArray()), ChangeActions()) }
        compose.onNode(isHeading()).assertExists()
        compose.onNodeWithText("Changed 12 files").assertExists()
        (1..3).forEach { row(it).assertExists() }
        compose.onAllNodes(hasContentDescription("File4.kt,", substring = true)).assertCountEquals(0)

        compose.onNodeWithText("Show all 12 files").performClick()
        row(12).assertExists()
        compose.onNodeWithText("Show fewer files").performSemanticsAction(SemanticsActions.OnClick)
        compose.onAllNodes(hasContentDescription("File12.kt,", substring = true)).assertCountEquals(0)
    }

    @Test
    fun `four files show whole, with no Show all`() {
        show { ChangesCard(card(*(1..4).map { change(it) }.toTypedArray()), ChangeActions()) }
        (1..4).forEach { row(it).assertExists() }
        compose.onAllNodesWithText("Show all", substring = true).assertCountEquals(0)
    }

    @Test
    fun `a row is one TalkBack stop with its menu as actions, and a tap opens the diff`() {
        show { ChangesCard(card(change(1), change(2)), ChangeActions()) }
        val node = row(1).fetchSemanticsNode()
        assertEquals(
            "File1.kt, Modified, 11 lines added, 1 removed, in …/core/data",
            node.config[SemanticsProperties.ContentDescription].single().replace(' ', ' '),
        )
        assertEquals(listOf("Open file", "Undo", "Copy path"), node.config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label })
        compose.onAllNodes(hasContentDescription("More actions for File1.kt")).assertCountEquals(0)

        row(1).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Net change this turn").assertExists()
    }

    @Test
    fun `Open file opens it in Locus, and Copy path copies the whole path`() {
        show { ChangesCard(card(change(1)), ChangeActions()) }
        row(1).performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Open file").performClick()
        compose.waitForIdle()
        assertEquals(listOf("app/src/core/data/File1.kt"), opened)

        row(1).performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Copy path").performClick()
        compose.waitForIdle()
        val clip = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java).primaryClip
        assertEquals("app/src/core/data/File1.kt", clip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun `Undo from the menu asks first`() {
        var undone = emptyList<Long>()
        show { ChangesCard(card(change(1), change(2)), ChangeActions(undo = { undone = it })) }
        row(2).performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Undo").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Undo File2.kt?").assertExists()
        assertTrue(undone.isEmpty(), "nothing undone before the user confirms")
    }

    @Test
    fun `a deleted file can't be opened, and an undone one can't be undone again`() {
        show {
            ChangesCard(card(change(1, TrackedChange.Kind.DELETED), change(2, undone = true), change(3, canUndo = false)), ChangeActions())
        }
        fun actions(n: Int) = row(n).fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }
        assertEquals(listOf("Undo", "Copy path"), actions(1))
        assertEquals(listOf("Open file", "Copy path"), actions(2))
        assertEquals(listOf("Open file", "Copy path"), actions(3))
        assertTrue(row(2).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single().startsWith("File2.kt, Undone"))
    }
}
