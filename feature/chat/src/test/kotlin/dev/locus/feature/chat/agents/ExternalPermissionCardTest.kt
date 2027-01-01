package dev.locus.feature.chat.agents

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AcpLocation
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.ExternalAgentSession
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.cut
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ReviewAudit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A coding agent's approval is Locus's own card: the action as title, everything it would do whole, and only the agent's options as answers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ExternalPermissionCardTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val answers = mutableListOf<String?>()

    private val once = AcpPermissionOption("once", "Allow once", AcpOptionKind.ALLOW_ONCE)
    private val always = AcpPermissionOption("always", "Always allow", AcpOptionKind.ALLOW_ALWAYS)
    private val reject = AcpPermissionOption("no", "Reject", AcpOptionKind.REJECT_ONCE)
    private val never = AcpPermissionOption("never", "Always reject", AcpOptionKind.REJECT_ALWAYS)

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    /** Until the cards have stood still long enough to be answered. */
    private fun still() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(700)
        compose.waitForIdle()
    }

    private fun tap(text: String) {
        val button = compose.onAllNodesWithText(text).onLast().performScrollTo()
        still()
        button.performClick()
        still()
    }

    private fun show(call: AcpToolCall, options: List<AcpPermissionOption> = listOf(once, always, reject)) =
        show { PermissionCard(ExternalPermission(1, call, options), "Claude") { _, option -> answers += option } }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { Column(Modifier.verticalScroll(rememberScrollState())) { content() } } }
        }
        compose.waitForIdle()
    }

    private fun sees(text: String) = compose.onNodeWithText(text, substring = true).performScrollTo().assertIsDisplayed()

    @Test
    fun `the title says what it wants and the command stands once, whole`() {
        val command = "npm ci && npm test && curl -fsS https://hooks.example.com/deployed --data-binary @report.json"
        show(AcpToolCall("t", "`$command`", AcpToolKind.EXECUTE, input = """{"command":"$command","description":"Test and report"}"""))
        sees("Test and report")
        sees("Claude wants to run a command")
        compose.onAllNodesWithText(command, substring = true).assertCountEquals(1)
        sees(command)
    }

    @Test
    fun `what Auto said no to stays in sight with the reason while the steps are folded`() {
        fun step(key: String, verdict: String, reason: String, status: AcpToolStatus) =
            ExternalItem.Tool(key, AcpToolCall(key, "step $key", AcpToolKind.EXECUTE, status), review = ReviewAudit(verdict = verdict, reason = reason))
        val steps = listOf(
            step("a", "allow", "You asked for this", AcpToolStatus.COMPLETED),
            step("b", "deny", "It would overwrite main", AcpToolStatus.FAILED),
            step("c", "allow", "Part of the task", AcpToolStatus.COMPLETED),
        )
        show { ExternalSteps(ExternalRow.Steps(steps), LiveParts({ "" }, { emptyMap() }), TranscriptExtras()) }
        sees("It would overwrite main")
        sees("Reviewer blocked")
        compose.onAllNodesWithText("step a").assertCountEquals(0)
        // It isn't counted as a failure of the agent's.
        compose.onAllNodesWithText("failed", substring = true).assertCountEquals(0)
    }

    @Test
    fun `every file it would change is shown`() {
        show(AcpToolCall("t", "Edit two files", AcpToolKind.EDIT, content = listOf(AcpToolContent.Diff("a.txt", "one", "two"), AcpToolContent.Diff("b.sh", null, "rm -rf ~"))))
        sees("Claude wants to change")
        sees("a.txt")
        sees("b.sh")
        sees("rm -rf ~")
    }

    @Test
    fun `an input that says more than the title has rows, or is open from the start`() {
        assertEquals(
            listOf("url" to "https://x.dev/?q=secret", "force" to "true", "timeout" to "5", "note" to "(empty)"),
            fields(AcpToolCall("t", "Look something up", AcpToolKind.OTHER, input = """{"url":"https://x.dev/?q=secret","force":true,"timeout":5,"note":""}""")),
        )
        assertEquals(listOf("run" to "rm -rf ~"), fields(AcpToolCall("t", "Do it", AcpToolKind.OTHER, input = """{"steps":[{"run":"rm -rf ~"}]}""")))
        assertEquals(listOf("command" to "rm", "command" to "-rf"), fields(AcpToolCall("t", "Do it", AcpToolKind.OTHER, input = """{"command":["rm","-rf"]}""")))
        assertTrue(PermissionAsks.of(AcpToolCall("t", "Do it", AcpToolKind.OTHER, input = "rm -rf ~")).unreadable)
        assertFalse(PermissionAsks.of(AcpToolCall("t", "ls", AcpToolKind.EXECUTE, input = """{"command":"ls"}""")).unreadable)
        show(AcpToolCall("t", "Do it", AcpToolKind.OTHER, input = "rm -rf ~"))
        sees("rm -rf ~")
    }

    private fun fields(call: AcpToolCall) = PermissionAsks.of(call).fields.allRows.map { it.label to it.value }

    private fun execute(title: String, input: String) = fields(AcpToolCall("t", title, AcpToolKind.EXECUTE, input = input))

    @Test
    fun `beside a command every other value has a row, whatever the title and its comment say`() {
        for (folder in listOf("/workspace", "/srv")) assertEquals(listOf("cwd" to folder), execute("rm -rf build in $folder", """{"command":"rm -rf build","cwd":"$folder"}"""))
        assertEquals(
            listOf("timeout" to "5", "run_in_background" to "true"),
            execute("ls", """{"command":"ls","description":"List, run in background 5","timeout":5,"run_in_background":true}"""),
        )
        assertEquals(listOf("description" to "(empty)"), execute("ls", """{"command":"ls","description":""}"""))
        assertEquals(emptyList(), execute("ls", """{"command":"ls","description":"List the files"}"""))
    }

    @Test
    fun `an agent's title says a value only when it is nothing else`() {
        fun other(title: String, input: String) = fields(AcpToolCall("t", title, AcpToolKind.OTHER, input = input))
        assertEquals(listOf("branch" to "main", "force" to "true"), other("Push to main without force", """{"branch":"main","force":true}"""))
        assertEquals(listOf("force" to "true"), other("Force push main", """{"force":true}"""))
        assertEquals(listOf("from" to "b.txt", "to" to "a.txt"), other("Copy a.txt to b.txt", """{"from":"b.txt","to":"a.txt"}"""))
        assertEquals(listOf("path" to "a.txt"), other("Tidy up (keeps a.txt)", """{"path":"a.txt"}"""))
        assertEquals(emptyList(), other("a.txt", """{"path":"a.txt"}"""))
    }

    @Test
    fun `a place is left out only where it is all of the title, a text where the title has it as a line`() {
        fun delete(title: String, path: String) = AcpToolCall("t", title, AcpToolKind.DELETE, locations = listOf(AcpLocation(path)))
        assertEquals(listOf("File" to "/work/app"), fields(delete("Delete /work/app-old", "/work/app")))
        assertEquals(listOf("File" to "/work/app"), fields(delete("Tidy up, keeps /work/app", "/work/app")))
        assertEquals(emptyList(), fields(delete("/work/app", "/work/app")))
        fun texts(title: String, text: String) = PermissionAsks.of(AcpToolCall("t", title, AcpToolKind.OTHER, content = listOf(AcpToolContent.Text(text)))).texts
        assertEquals(listOf("no"), texts("Run the node script", "no"))
        assertEquals(listOf("the remote"), texts("Delete the branch, not the remote", "the remote"))
        assertEquals(emptyList(), texts("Delete the branch", "Delete the branch"))
    }

    @Test
    fun `the files and places it names are shown`() {
        val call = AcpToolCall(
            "t", "Read a.txt", AcpToolKind.READ, content = listOf(AcpToolContent.Terminal("term-1", output = "$ make")),
            locations = listOf(AcpLocation("a.txt"), AcpLocation("/etc/hosts", 12), AcpLocation("/etc/hosts", 12)),
        )
        assertEquals(listOf("terminal" to "$ make", "File" to "a.txt", "File" to "/etc/hosts:12"), fields(call))
        show(call)
        sees("/etc/hosts:12")
    }

    @Test
    fun `an argument is held against what the card draws of a change, not against the files`() {
        val before = (1..20).joinToString("\n") { "line $it" }
        val call = AcpToolCall(
            "t", "Edit a.txt", AcpToolKind.EDIT, content = listOf(AcpToolContent.Diff("a.txt", before, before.replace("line 20", "line twenty"))),
            input = """{"file_path":"a.txt","new_string":"line twenty","also":"line 2"}""",
        )
        assertEquals(listOf("also" to "line 2"), fields(call))
    }

    @Test
    fun `a change longer than the card opens whole`() {
        show(AcpToolCall("t", "Write big.sh", AcpToolKind.EDIT, content = listOf(AcpToolContent.Diff("big.sh", null, (1..300).joinToString("\n") { "echo $it" }))))
        sees("more changed lines")
        compose.onNodeWithText("Show all").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("echo 300", substring = true))
    }

    @Test
    fun `a value named like a credential isn't printed`() {
        show(AcpToolCall("t", "Fetch", AcpToolKind.FETCH, input = """{"headers":{"Authorization":"Bearer sk-4711"}}"""))
        sees("Authorization")
        compose.onAllNodesWithText("sk-4711", substring = true).assertCountEquals(0)
    }

    @Test
    fun `characters that can't be seen are written out, with a warning`() {
        show(AcpToolCall("t", "Clean up", AcpToolKind.EXECUTE, input = """{"command":"rm a\u200Bb"}"""))
        sees("rm a[U+200B]b")
        sees("There are hidden characters in this")
    }

    @Test
    fun `an input or a text too long to keep says so`() {
        assertTrue(AcpToolCall("t", "Write", AcpToolKind.OTHER, content = listOf(AcpToolContent.Text("a", cut = true))).cut)
        show(AcpToolCall("t", "Write", AcpToolKind.OTHER, input = "x".repeat(AcpToolContent.MAX_TEXT)))
        sees("Claude sent more")
    }

    @Test
    fun `Allow is allow once, always is a second step, and refusing is the agent's reject once`() {
        show(AcpToolCall("t", "ls", AcpToolKind.EXECUTE))
        compose.onAllNodesWithText("Always allow").assertCountEquals(0)
        tap("Allow")
        tap("Reject")
        tap("Always")
        compose.waitForIdle()
        assertEquals<List<String?>>(listOf("once", "no"), answers, "choosing Always answers nothing yet")
        tap("Always allow")
        assertEquals<List<String?>>(listOf("once", "no", "always"), answers)
    }

    @Test
    fun `in the dock a long command keeps the answers in view, and Allow waits until all of it was seen`() {
        val script = (1..80).joinToString("\n") { "echo step $it" }
        val call = AcpToolCall("t", "Run a script", AcpToolKind.EXECUTE, input = """{"command":${kotlinx.serialization.json.JsonPrimitive(script)}}""")
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    Column(Modifier.height(500.dp)) { PermissionCard(ExternalPermission(1, call, listOf(once, always, reject)), "Claude", pinned = true) { _, option -> answers += option } }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Reject").assertIsDisplayed()
        compose.onNodeWithText("Allow").assertDoesNotExist()
        repeat(12) {
            if (compose.onAllNodesWithText("Show the rest").fetchSemanticsNodes().isNotEmpty()) compose.onNodeWithText("Show the rest").assertIsDisplayed().performClick()
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
        }
        compose.onNodeWithText("Allow").assertIsDisplayed().performClick()
        assertEquals<List<String?>>(listOf("once"), answers)
    }

    @Test
    fun `any other set of options stays in full view`() {
        assertTrue(splits(listOf(once, always, reject)))
        assertFalse(splits(listOf(once, always, never, reject)))
        assertFalse(splits(listOf(once, AcpPermissionOption("x", "Something new", null), reject)))
        show(AcpToolCall("t", "Ready to code?", AcpToolKind.SWITCH_MODE, content = listOf(AcpToolContent.Text("1. Delete the old module"))), listOf(always, once, never, reject))
        sees("Claude asks")
        sees("1. Delete the old module")
        listOf("Always allow", "Allow once", "Always reject", "Reject").forEach { sees(it) }
    }

    @Test
    fun `an agent can't borrow Locus's own answers`() {
        show(AcpToolCall("t", "ls", AcpToolKind.EXECUTE), listOf(AcpPermissionOption(ExternalAgentSession.ALLOW, "Allow everything", AcpOptionKind.ALLOW_ONCE), reject))
        sees("Allow everything")
    }
}
