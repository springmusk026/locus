package dev.locus.feature.chat.agents

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.speech.RecognitionService
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.data.acp.AcpElicitAnswer
import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitOption
import dev.locus.core.data.acp.AcpElicitValue
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.VoicePause
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.voice.VoiceEars
import dev.locus.feature.chat.voice.VoiceEngine
import dev.locus.feature.chat.voice.VoiceExtras
import dev.locus.feature.chat.voice.VoiceMouth
import dev.locus.feature.chat.voice.VoicePhase
import dev.locus.feature.chat.voice.VoiceRules
import dev.locus.feature.chat.voice.VoiceScreen
import dev.locus.feature.chat.voice.VoiceSession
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

/**
 * Voice mode in a coding agent's chat (docs/design/voice-mode.md, "Coding-agent chats"): the ways in (the mic's
 * long-press, the + sheet while the agent works), and that nothing said aloud allows a permission or sends an answer:
 * the chat's real voice adapter ([agentVoiceAgent]) under a real [VoiceSession], with only the card's tap doing it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class AgentVoiceUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val header = ExternalChatHeader("Fix the build", claude, ExternalWhere.Phone("app"))

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        // A speech recognizer on the phone, so the mic and Voice mode are offered.
        val recognizer = ResolveInfo().apply { serviceInfo = ServiceInfo().apply { packageName = "com.example.speech"; name = "Recognizer" } }
        shadowOf(context.packageManager).addResolveInfoForIntent(Intent(RecognitionService.SERVICE_INTERFACE), recognizer)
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
        val button = compose.onNodeWithText(text)
        if (compose.onAllNodes(hasScrollAction()).fetchSemanticsNodes().isNotEmpty()) button.performScrollTo()
        still()
        button.performClick()
        still()
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false) { content() } } }
        compose.waitForIdle()
    }

    private val transcript = ExternalTranscript(listOf(ExternalItem.User("u0", "Fix the build", 0)), next = 1)

    // ------------------------------------------------------------ ways in

    @Test
    fun `holding the mic opens voice mode`() {
        var opened = 0
        show { ExternalComposer("", {}, ExternalChatState(phase = ExternalPhase.Ready), header, onSend = {}, onStop = {}, offer = ComposerOffer(onVoiceMode = { opened++ })) }
        compose.onNodeWithContentDescription("Speak").performSemanticsAction(SemanticsActions.OnLongClick)
        assertEquals(1, opened)
    }

    @Test
    fun `the + sheet offers Voice mode while the agent works, and only that`() {
        var opened = 0
        val working = ExternalChatState(phase = ExternalPhase.Working(0), transcript = transcript)
        show { ExternalComposer("", {}, working, header, onSend = {}, onStop = {}, offer = ComposerOffer(onVoiceMode = { opened++ }, onAttach = { kotlinx.coroutines.CompletableDeferred(0) })) }
        compose.onNodeWithContentDescription("Add and set up").assertIsEnabled().performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("Photos").assertCountEquals(0)
        compose.onNodeWithText("Voice mode").performClick()
        compose.waitForIdle()
        assertEquals(1, opened)
    }

    // ------------------------------------------------------------ speech never allows

    private class Ears : VoiceEars {
        override fun listen() = Unit
        override fun stop() = Unit
        override fun cancel() = Unit
    }

    private class Mouth : VoiceMouth {
        var last = 0
        override fun speak(text: String, id: Int) { last = id }
        override fun stop() = Unit
    }

    private val options = listOf(
        AcpPermissionOption("once", "Allow once", AcpOptionKind.ALLOW_ONCE),
        AcpPermissionOption("always", "Always allow", AcpOptionKind.ALLOW_ALWAYS),
        AcpPermissionOption("never", "Always reject", AcpOptionKind.REJECT_ALWAYS),
        AcpPermissionOption("no", "Reject", AcpOptionKind.REJECT_ONCE),
    )
    private val permission = ExternalPermission(5, AcpToolCall("t5", "npm publish", AcpToolKind.EXECUTE), options)

    @Test
    fun `nothing said allows a permission, a no refuses it once, and Allow is the card's tap`() {
        val answers = mutableListOf<Pair<Long, String?>>()
        val state = ExternalChatState(phase = ExternalPhase.Working(1), transcript = transcript, permissions = listOf(permission))
        val actions = ExternalChatActions(onAnswer = { id, option -> answers += id to option })
        val mouth = Mouth()
        val s = VoiceSession(Ears(), mouth, agentVoiceAgent({ state }, actions, onSend = {}) { _, _ -> }, { 0L }, VoiceSettings(pause = VoicePause.QUICK, spokenStatus = false), rules = VoiceRules.AGENT)
        s.onAgent(agentVoiceView(state, claude.name))
        s.start()
        for (said in listOf("yes", "allow", "confirm", "go ahead", "yes allow it", "allow once", "always allow")) {
            s.heardPartial(said)
            s.heard(said)
            s.spoken(mouth.last)
            s.heard(said)
            s.tap()
            s.heard(said)
        }
        assertTrue(answers.isEmpty(), "answered by voice: $answers")
        assertTrue(s.phase.value is VoicePhase.TapScreen)
        // A clear no: the agent's "reject once", never "reject always".
        s.tap()
        s.heard("no")
        assertEquals<List<Pair<Long, String?>>>(listOf(5L to "no"), answers)

        // The card on the voice screen is the chat's own: its Allow is a tap.
        answers.clear()
        show {
            VoiceScreen(
                VoicePhase.TapScreen("Allowing needs a tap."), 0f, VoiceEngine("On-device recognition", true, ""), null, {}, { _, _ -> }, {},
                VoiceExtras(agentName = claude.name, card = { PermissionCard(permission, claude.name, onAnswer = actions.onAnswer) }),
            )
        }
        tap("Allow once")
        assertEquals<List<Pair<Long, String?>>>(listOf(5L to "once"), answers)
    }

    @Test
    fun `when only a tap answers an approval, the circle is no button that could be taken for it`() {
        val request = ApprovalRequest("c", "k", "browser_click", ToolRisk.WRITE, "Tap “Pay” on shop.example", "{}", flags = setOf(ApprovalFlag.MUST_CONFIRM))
        val answers = mutableListOf<Boolean>()
        var taps = 0
        show {
            VoiceScreen(VoicePhase.TapApproval(request, "It needs a tap."), 0f, VoiceEngine("On-device recognition", true, ""), request, { taps++ }, { _, allowed -> answers += allowed }, {})
        }
        compose.onAllNodesWithContentDescription("Tap to answer").assertCountEquals(0)
        compose.onNodeWithText("Tap “Pay” on shop.example").performScrollTo()
        tap("Allow")
        assertEquals(listOf(true), answers)
        assertEquals(0, taps)
    }

    private val database = ExternalQuestion(
        2,
        AcpElicitation(
            AcpElicitation.Mode.FORM, "Which database?", sessionId = "s1",
            fields = listOf(
                AcpElicitField.Choice("question_0", "Database", options = listOf(AcpElicitOption("pg", "PostgreSQL"), AcpElicitOption("sqlite", "SQLite"))),
                AcpElicitField.Text("question_0_custom", "Other"),
            ),
        ),
    )

    @Test
    fun `a spoken answer is filled into the card, and only Send sends it`() {
        val sent = mutableListOf<AcpElicitAnswer>()
        val state = ExternalChatState(phase = ExternalPhase.Working(1), transcript = transcript, questions = listOf(database))
        val actions = ExternalChatActions(questions = ExternalQuestionActions(onAnswer = { _, a -> sent += a }))
        var suggested by mutableStateOf<VoiceSuggestion?>(null)
        val mouth = Mouth()
        val s = VoiceSession(Ears(), mouth, agentVoiceAgent({ state }, actions, onSend = {}) { _, fill -> suggested = VoiceSuggestion((suggested?.seq ?: 0) + 1, fill) }, { 0L }, VoiceSettings(pause = VoicePause.QUICK, spokenStatus = false), rules = VoiceRules.AGENT)
        s.onAgent(agentVoiceView(state, claude.name))
        s.start()
        for (said in listOf("yes", "send it", "confirm", "go ahead")) {
            s.spoken(mouth.last)
            s.tap()
            s.heard(said)
        }
        s.spoken(mouth.last)
        s.tap()
        s.heard("the second one")
        assertEquals(AcpElicitValue.Text("sqlite"), suggested?.fill?.values?.get("question_0"))
        assertTrue(sent.isEmpty(), "sent by voice: $sent")
        show {
            VoiceScreen(
                VoicePhase.TapScreen("Check the answer, then tap Send."), 0f, VoiceEngine("On-device recognition", true, ""), null, {}, { _, _ -> }, {},
                VoiceExtras(agentName = claude.name, card = { ExternalQuestionCard(database, claude.name, actions.questions, suggested = suggested) }),
            )
        }
        tap("Send")
        compose.waitForIdle()
        assertEquals(1, sent.size)
        val content = (sent.single() as AcpElicitAnswer.Accept).content
        assertEquals(AcpElicitValue.Text("sqlite"), content["question_0"], "the card sends what voice filled in")
    }

    @Test
    fun `the same spoken answer again goes back into the card after a tap changed it, and Send sends it`() {
        val sent = mutableListOf<AcpElicitAnswer>()
        val state = ExternalChatState(phase = ExternalPhase.Working(1), transcript = transcript, questions = listOf(database))
        val actions = ExternalChatActions(questions = ExternalQuestionActions(onAnswer = { _, a -> sent += a }))
        var suggested by mutableStateOf<VoiceSuggestion?>(null)
        val agent = agentVoiceAgent({ state }, actions, onSend = {}) { _, fill -> suggested = VoiceSuggestion((suggested?.seq ?: 0) + 1, fill) }
        show { ExternalQuestionCard(database, claude.name, actions.questions, suggested = suggested) }
        assertEquals("SQLite", agent.fill(questionKey(database), "SQLite"))
        compose.waitForIdle()
        // The user changes it on the card, then says the same answer again.
        tap("PostgreSQL")
        compose.waitForIdle()
        assertEquals("SQLite", agent.fill(questionKey(database), "SQLite"))
        compose.waitForIdle()
        tap("Send")
        compose.waitForIdle()
        assertEquals(AcpElicitValue.Text("sqlite"), (sent.single() as AcpElicitAnswer.Accept).content["question_0"])
    }

    @Test
    fun `refusing by voice says whether a request was waiting`() {
        val answers = mutableListOf<Pair<Long, String?>>()
        val actions = ExternalChatActions(onAnswer = { id, option -> answers += id to option })
        var state = ExternalChatState(phase = ExternalPhase.Working(1), transcript = transcript, permissions = listOf(permission))
        val agent = agentVoiceAgent({ state }, actions, onSend = {}) { _, _ -> }
        assertTrue(agent.deny(permissionKey(permission)))
        state = state.copy(permissions = emptyList())
        kotlin.test.assertFalse(agent.deny(permissionKey(permission)), "answered on its card meanwhile")
        assertEquals<List<Pair<Long, String?>>>(listOf(5L to "no"), answers)
    }

    @Test
    fun `voice mode waits for the real settings before it starts`() {
        var settings by mutableStateOf<VoiceSettings?>(null)
        val open = AgentVoiceOpen(mutableStateOf(true), available = true)
        show {
            AgentVoiceOver(open, ExternalChatState(phase = ExternalPhase.Ready), claude.name, ExternalChatActions(), settings, onSend = {}) {
                androidx.compose.material3.Text("The chat")
            }
        }
        compose.onAllNodesWithText("Voice mode needs the microphone").assertCountEquals(0)
        settings = VoiceSettings(pause = VoicePause.QUICK, autoListen = false)
        compose.waitForIdle()
        compose.onAllNodesWithText("Voice mode needs the microphone").assertCountEquals(1)
    }

    @Test
    @Config(qualifiers = "w720dp-h360dp-mdpi")
    fun `on a short screen the orb, Stop, the card and End voice mode are all in reach`() {
        var stops = 0
        var ended = 0
        show {
            VoiceScreen(
                VoicePhase.TapScreen("Allowing needs a tap."), 0f, VoiceEngine("On-device recognition", true, "Speech is turned into text on this phone."), null, {}, { _, _ -> }, { ended++ },
                VoiceExtras(
                    agentName = claude.name,
                    card = { PermissionCard(permission, claude.name) { _, _ -> } },
                    status = { VoiceStop(stopping = false, onStop = { stops++ }) },
                    asking = true,
                ),
            )
        }
        compose.onNodeWithText("Stop").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("Allow once").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("End voice mode").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, stops)
        assertEquals(1, ended)
    }
}
