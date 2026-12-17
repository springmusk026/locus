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
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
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

/** The reply's file list on screen: folding, a tap opens, the menu and TalkBack's actions hold the rest. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ChatFilesUiTest {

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

    private fun kt(n: Int) = ChatFile(
        "k$n", "File$n.kt", "/workspace/app/src/core/data/File$n.kt", ChatFile.Status.READY,
        SentFileInfo("File$n.kt", 1_000L * n, "/nonexistent/File$n.kt", "text/plain", "app/src/core/data/File$n.kt"),
    )

    @Test
    fun `six files show three and a Show all row that opens and closes the rest`() {
        show { ChatFilesGroup((1..6).map(::kt), "g") }
        compose.onNodeWithText("6 files").assertExists()
        listOf("File1.kt", "File2.kt", "File3.kt").forEach { compose.onAllNodes(hasContentDescription(it, substring = true)).assertCountEquals(1) }
        compose.onAllNodes(hasContentDescription("File4.kt", substring = true)).assertCountEquals(0)

        compose.onNodeWithText("Show all 6 files").performClick()
        compose.onAllNodes(hasContentDescription("File6.kt", substring = true)).assertCountEquals(1)
        compose.onNodeWithText("Show fewer files").performClick()
        compose.onAllNodes(hasContentDescription("File6.kt", substring = true)).assertCountEquals(0)
    }

    @Test
    fun `a tap opens the file in Locus, and each row is one TalkBack stop with the menu as its actions`() {
        show { ChatFilesGroup(listOf(kt(1), kt(2)), "g") }
        val row = compose.onNode(hasContentDescription("File1.kt", substring = true) and hasClickAction())
        val node = row.fetchSemanticsNode()
        val label = node.config[SemanticsProperties.ContentDescription].single()
        assertEquals("File1.kt, 1000 B, in …/core/data", label.replace(" ", " "), "name, size and the short folder; never the whole path")
        val actions = node.config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }
        assertEquals(listOf("Open with another app", "Share", "Save to device", "Copy path"), actions)
        // The ⋮ inside isn't a stop of its own: no other clickable node names this file.
        compose.onAllNodes(hasContentDescription("More actions for File1.kt")).assertCountEquals(0)

        row.performClick()
        compose.waitForIdle()
        assertEquals(listOf("app/src/core/data/File1.kt"), opened)
    }

    @Test
    fun `a long press opens the menu, and Copy path copies the whole path`() {
        show { ChatFilesGroup(listOf(kt(1)), "g") }
        compose.onNode(hasContentDescription("File1.kt", substring = true) and hasClickAction()).performSemanticsAction(SemanticsActions.OnLongClick)
        listOf("Open with another app", "Share", "Save to device", "Copy path").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("Copy path").performClick()
        compose.waitForIdle()
        val clip = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java).primaryClip
        assertEquals("/workspace/app/src/core/data/File1.kt", clip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun `a file that isn't there says so, and a tap offers Copy path rather than opening nothing`() {
        show { ChatFilesGroup(listOf(ChatFile("m", "draft.md", "/root/notes/draft.md", ChatFile.Status.MISSING)), "g") }
        val row = compose.onNode(hasContentDescription("draft.md", substring = true) and hasClickAction())
        assertTrue(row.fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single().contains("Not found"))
        row.performClick()
        compose.onNodeWithText("Copy path").assertExists()
        compose.onAllNodesWithText("Share").assertCountEquals(0)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `a file on the SSH machine is read with its whole path, as that's all there is of it`() {
        show { ChatFilesGroup(listOf(ChatFile("r", "server.log", "/home/me/garden-app/logs/server.log", ChatFile.Status.REMOTE)), "g") }
        val label = compose.onNode(hasContentDescription("server.log", substring = true) and hasClickAction()).fetchSemanticsNode()
            .config[SemanticsProperties.ContentDescription].single()
        assertEquals("server.log, On the agent's machine, in /home/me/garden-app/logs/server.log", label)
    }
}
