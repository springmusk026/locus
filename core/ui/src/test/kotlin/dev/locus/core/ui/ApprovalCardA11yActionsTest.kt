package dev.locus.core.ui

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.ApprovalAnswer
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.ApprovalScope
import dev.locus.core.agent.RememberOffer
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.ToolRisk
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
import org.robolectric.shadows.ShadowDialog

/** TalkBack's Actions menu on the approval card: its answers, the Allow menu's choices and Details, without finding each button. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ApprovalCardA11yActionsTest {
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

    private val npmTest = ApprovalScope("run_command", ApprovalScopeKind.COMMAND, "npm test", "npm test")

    private fun request(remember: RememberOffer? = null, siteForTask: String? = null) = ApprovalRequest(
        conversationId = "c",
        callId = "t1",
        toolName = "run_command",
        risk = ToolRisk.EXECUTE,
        summary = "Run: npm test",
        argumentsJson = """{"command":"npm test"}""",
        remember = remember,
        siteForTask = siteForTask,
    )

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { content() } }
        }
        compose.waitForIdle()
        // Until the card has stood still long enough to be answered ([StillCard]).
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
    }

    private fun card(
        request: ApprovalRequest,
        answerable: Boolean = true,
        withReason: Boolean = true,
        onDetails: (() -> Unit)? = null,
        allowLabel: String? = null,
        denyLabel: String? = null,
    ) = show {
        ApprovalCard(
            request,
            onAnswer = { key, allowed -> calls += "answer:$key:$allowed" },
            onRemember = { key, answer -> calls += "remember:$key:$answer" },
            onDetails = onDetails,
            allowLabel = allowLabel,
            denyLabel = denyLabel,
            answerable = answerable,
            onDenyWithReason = if (withReason) { key, reason -> calls += "reason:$key:$reason" } else null,
        )
    }

    private val hasActions = SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)

    private fun actions(): List<CustomAccessibilityAction> {
        compose.waitForIdle()
        val config = compose.onNode(hasActions).fetchSemanticsNode().config
        // TalkBack only offers custom actions on a node it can focus: one that's tappable or speaks.
        assertTrue(SemanticsActions.OnClick in config || SemanticsProperties.Text in config || SemanticsProperties.ContentDescription in config)
        return config[SemanticsActions.CustomActions]
    }

    private fun labels() = actions().map { it.label }

    private fun invoke(label: String) {
        val action = actions().first { it.label == label }
        compose.runOnUiThread { action.action() }
        compose.waitForIdle()
    }

    @Test
    fun `a card offers Allow, the Allow menu's choices, Deny, Deny with a reason and Details, in that order`() {
        card(request(RememberOffer(npmTest, always = true), siteForTask = "images.unsplash.com"))
        assertEquals(
            listOf(
                "Allow",
                "Allow npm test in this chat",
                "Always allow npm test",
                "Allow images.unsplash.com for the rest of this task",
                "Deny",
                "Deny with a reason",
                "Details",
            ),
            labels(),
        )
    }

    @Test
    fun `nothing to remember and no reason leaves Allow, Deny and Details`() {
        card(request(), withReason = false)
        assertEquals(listOf("Allow", "Deny", "Details"), labels())
    }

    @Test
    fun `a proposal's actions take its Approve and Decline labels`() {
        card(request(), withReason = false, allowLabel = "Approve", denyLabel = "Decline")
        assertEquals(listOf("Approve", "Decline", "Details"), labels())
    }

    @Test
    fun `an expired card, which shows no answers, offers only Details`() {
        card(request(RememberOffer(npmTest, always = true)), answerable = false)
        assertEquals(listOf("Details"), labels())
    }

    @Test
    fun `invoking the answers calls the card's handlers`() {
        card(request(RememberOffer(npmTest, always = true)))
        invoke("Allow")
        invoke("Allow npm test in this chat")
        invoke("Always allow npm test")
        invoke("Deny")
        assertEquals(
            listOf("answer:$KEY:true", "remember:$KEY:${ApprovalAnswer.ALLOW_FOR_CHAT}", "remember:$KEY:${ApprovalAnswer.ALLOW_ALWAYS}", "answer:$KEY:false"),
            calls,
        )
    }

    @Test
    fun `Deny with a reason opens the reason sheet, as Deny's long press does`() {
        card(request())
        invoke("Deny with a reason")
        // The sheet's message: nothing else on the card says it.
        compose.onNodeWithText(ApplicationProvider.getApplicationContext<Context>().getString(R.string.ui_approval_reason_message)).assertExists()
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `Details expands the arguments in the card and then reads Hide details`() {
        card(request())
        invoke("Details")
        assertEquals("Hide details", labels().last())
        compose.onNodeWithText("run_command").assertExists()
        invoke("Hide details")
        assertEquals("Details", labels().last())
    }

    @Test
    fun `with a Details handler, Details calls it and keeps its label`() {
        card(request(), onDetails = { calls += "details" })
        invoke("Details")
        assertEquals(listOf("details"), calls)
        assertEquals("Details", labels().last())
    }

    private companion object {
        /** The request's key, as the card answers it ([ApprovalRequest.key]). */
        val KEY = ApprovalRequest(conversationId = "c", callId = "t1", toolName = "", risk = ToolRisk.EXECUTE, summary = "", argumentsJson = "{}").key
    }

    @Test
    fun `the reason sheet goes with its request, not over the next one`() {
        var shown by mutableStateOf(request())
        show { ApprovalCard(shown, onAnswer = { _, _ -> }, onRemember = { _, _ -> }, onDenyWithReason = { key, reason -> calls += "$key:$reason" }) }
        compose.onNodeWithText("Deny").performTouchInput { longClick() }
        compose.waitForIdle()
        val sheet = ShadowDialog.getLatestDialog()
        assertTrue(sheet.isShowing)
        compose.mainClock.autoAdvance = false
        scenario!!.onActivity { shown = shown.copy(callId = "t2") }
        repeat(3) {
            compose.waitForIdle()
            compose.mainClock.advanceTimeByFrame()
        }
        assertFalse(sheet.isShowing, "gone at once: sliding away it would sit over the next request")
    }
}
