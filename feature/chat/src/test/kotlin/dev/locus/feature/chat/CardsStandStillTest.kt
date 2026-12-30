package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.BudgetLimit
import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitOption
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.agent.BudgetPause
import dev.locus.core.data.agent.ReviewerBlock
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ProposedPlan
import dev.locus.core.ui.UsageTarget
import dev.locus.feature.chat.agents.ExternalQuestionActions
import dev.locus.feature.chat.agents.ExternalQuestionCard
import dev.locus.feature.chat.agents.PermissionCard
import kotlin.test.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Every card in a chat that asks is answered as an approval is: once it stood still for half a second, and only for what the press began on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class CardsStandStillTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var shown by mutableIntStateOf(1)
    private val calls = mutableListOf<String>()

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    private fun pass(ms: Long) {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    private fun root() = compose.onAllNodes(isRoot()).onFirst()

    /** [card] shows the number asked; each of [answers] is a button's words and what it calls. */
    private fun answered(vararg answers: Pair<String, String>, card: @Composable (Int) -> Unit) {
        for ((button, call) in answers) {
            shown = 1
            calls.clear()
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { it.setContent { LocusTheme(darkTheme = false) { Column(Modifier.verticalScroll(rememberScrollState())) { card(shown) } } } }
                compose.waitForIdle()
                val b = compose.onNodeWithText(button).getUnclippedBoundsInRoot()
                val at = Offset((b.left + b.right).value / 2, (b.top + b.bottom).value / 2)
                fun tap() = root().performTouchInput { down(at); up() }.also { compose.waitForIdle() }
                tap()
                assertEquals(emptyList(), calls, "$button: just came in")
                pass(600)
                tap()
                assertEquals(listOf("1:$call"), calls, button)
                // The next one in its place, and a finger that was down before it came.
                root().performTouchInput { down(at) }
                shown = 2
                pass(600)
                root().performTouchInput { up() }
                compose.waitForIdle()
                assertEquals(listOf("1:$call"), calls, "$button: pressed on the one before")
                shown = 3
                compose.waitForIdle()
                tap()
                assertEquals(listOf("1:$call"), calls, "$button: just took its place")
                pass(600)
                tap()
                assertEquals(listOf("1:$call", "3:$call"), calls, button)
            }
        }
    }

    private val once = AcpPermissionOption("once", "Allow once", AcpOptionKind.ALLOW_ONCE)
    private val always = AcpPermissionOption("always", "Always allow", AcpOptionKind.ALLOW_ALWAYS)
    private val reject = AcpPermissionOption("no", "Reject", AcpOptionKind.REJECT_ONCE)
    private val never = AcpPermissionOption("never", "Always reject", AcpOptionKind.REJECT_ALWAYS)

    @Composable
    private fun Permission(n: Int, options: List<AcpPermissionOption>) =
        PermissionCard(ExternalPermission(n.toLong(), AcpToolCall("t$n", "ls", AcpToolKind.EXECUTE), options), "Claude") { id, option -> calls += "$id:$option" }

    @Test
    fun `a coding agent's request with two answers`() = answered("Allow" to "once", "Reject" to "no") { Permission(it, listOf(once, always, reject)) }

    @Test
    fun `a coding agent's request with its options as a list`() =
        answered("Allow once" to "once", "Reject" to "no", "Always reject" to "never") { Permission(it, listOf(once, reject, never)) }

    @Test
    fun `a coding agent's question`() = answered("Send" to "Accept") { n ->
        val field = AcpElicitField.Choice("db", "Database", options = listOf(AcpElicitOption("pg", "PostgreSQL")))
        val question = ExternalQuestion(n.toLong(), AcpElicitation(AcpElicitation.Mode.FORM, "Which?", sessionId = "s", fields = listOf(field)))
        ExternalQuestionCard(question, "Claude", ExternalQuestionActions(onAnswer = { id, a -> calls += "$id:${a::class.simpleName}" }))
    }

    @Test
    fun `a plan`() = answered("Approve and run" to "run", "Cancel" to "drop") { n ->
        val plan = ChatItem.Plan("$n", ProposedPlan("Move the server", listOf("Copy the files")), PlanStatus.Waiting)
        PlanCard(plan, actionable = true, onApprove = { calls += "$n:run" }, onEdit = {}, onCancel = { calls += "$n:drop" })
    }

    @Test
    fun `a budget pause`() = answered("Continue" to "true", "Stop" to "false") { n ->
        BudgetPauseCard(BudgetPause(BudgetLimit.TOKENS, "Paused: limit $n."), null, UsageTarget(), { calls += "$n:$it" }, Modifier)
    }

    @Test
    fun `a call the reviewer stopped`() = answered("Run anyway" to "run") { n ->
        ReviewerBlockChips(listOf(ReviewerBlock("$n", "run_command", "Run: ls", "{}", "Not needed")), onRunAnyway = { calls += "$it:run" }, onDismiss = {})
    }
}
