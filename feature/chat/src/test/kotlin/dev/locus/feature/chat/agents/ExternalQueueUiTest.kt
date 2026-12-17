package dev.locus.feature.chat.agents

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalQueued
import dev.locus.core.data.acp.ExternalSteering
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.acp.AcpToolCall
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
import kotlin.test.assertNull

/** Queued messages in a coding-agent chat: their rows, and each bubble as one TalkBack node with its buttons as actions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ExternalQueueUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val kiro = AgentCatalog.find("kiro", emptyList())!!
    private val header = ExternalChatHeader("Fix the build", kiro, ExternalWhere.Phone("app"))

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
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false) { content() } } }
        compose.waitForIdle()
    }

    private val transcript = ExternalTranscript(listOf(ExternalItem.User("u0", "Fix the build", 0)), next = 1)
    private val working = ExternalChatState(
        phase = ExternalPhase.Working(0),
        transcript = transcript,
        steering = ExternalSteering.KIRO,
        queue = listOf(ExternalQueued("q1", "also the tests", 1), ExternalQueued("q2", "and the docs", 2), ExternalQueued("q3", "read me", 3, steer = ExternalQueued.Steer.STEERED)),
    )

    @Test
    fun `queued rows come last, in order, with when each goes and what Send now does`() {
        val rows = externalRows(working, emptyMap()).filterIsInstance<ExternalRow.Queued>()
        assertEquals(listOf("q1", "q2", "q3"), rows.map { it.item.id })
        assertEquals(listOf(1, 2, 3), rows.map { it.position })
        assertEquals(listOf(QueuedWait.TURN, QueuedWait.TURN, QueuedWait.STEERED), rows.map { it.wait })
        assertEquals(listOf(QueuedSendNow.STEER, QueuedSendNow.STEER, null), rows.map { it.sendNow })
        assertEquals(externalRows(working, emptyMap()).last().key, "queued:q3")

        // A permission pending: no steering into it, Stop & send instead.
        val asking = working.copy(permissions = listOf(ExternalPermission(1, AcpToolCall("t1", "Deploy"), emptyList())))
        assertEquals(QueuedSendNow.STOP_AND_SEND, externalRows(asking, emptyMap()).filterIsInstance<ExternalRow.Queued>().first().sendNow)

        // Held after Stop or a restart: not sent yet, no Send now (the banner sends them).
        val held = working.copy(phase = ExternalPhase.Ready, queue = working.queue.take(1), queueHeld = true)
        val row = externalRows(held, emptyMap()).filterIsInstance<ExternalRow.Queued>().single()
        assertEquals(QueuedWait.HELD, row.wait)
        assertNull(row.sendNow)
    }

    @Test
    fun `each queued bubble is one TalkBack node with Edit, Remove and Send now as its actions`() {
        val done = mutableListOf<String>()
        val actions = QueueRowActions(onEdit = { done += "edit:${it.id}" }, onRemove = { done += "remove:$it" }, onSendNow = { done += "now:$it" })
        val row = externalRows(working, emptyMap()).filterIsInstance<ExternalRow.Queued>()[1]
        show { QueuedLine(row, header.spec.name, actions) }
        val node = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Queued 2 of 3: and the docs. Goes when Kiro CLI is done")))
        val custom = node.fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty()
        assertEquals(listOf("Edit", "Remove", "Send now"), custom.map { it.label })
        custom.forEach { it.action() }
        assertEquals(listOf("edit:q2", "remove:q2", "now:q2"), done)
        // The buttons aren't separate stops for TalkBack.
        compose.onAllNodesWithText("Edit").assertCountEquals(0)
    }

    @Test
    fun `a steered bubble says the agent reads it after its step, with nothing to take back`() {
        val row = externalRows(working, emptyMap()).filterIsInstance<ExternalRow.Queued>()[2]
        show { QueuedLine(row, header.spec.name, QueueRowActions()) }
        val node = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Queued 3 of 3: read me. Kiro CLI reads this after its current step")))
        assertEquals(emptyList(), node.fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label })
    }
}
