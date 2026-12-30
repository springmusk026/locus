package dev.locus.feature.chat.agents

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.acp.ExternalQueued
import dev.locus.core.data.acp.ExternalSteering
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import dev.locus.feature.chat.voice.ListenFor
import dev.locus.feature.chat.voice.VoiceEngine
import dev.locus.feature.chat.voice.VoiceExtras
import dev.locus.feature.chat.voice.VoicePhase
import dev.locus.feature.chat.voice.VoiceScreen
import org.junit.Before
import org.junit.Test
import org.robolectric.Shadows.shadowOf

/** Voice mode over a coding agent's chat (docs/design/voice-mode.md, "Coding-agent chats"): its cards, Stop, and why it stopped. */
class AgentVoiceScreenshots : ScreenshotTest() {
    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val name = claude.name
    private val engine = VoiceEngine("On-device recognition", true, "Speech is turned into text on this phone.")
    private val words = AgentVoiceWords()

    /** Notifications on, so the permission card shows as it does for most people. */
    @Before
    fun notificationsOn() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
    }

    private fun voice(shot: String, phase: VoicePhase, extras: VoiceExtras, variants: List<Variant> = Variant.phone) = snap(shot, variants = variants) {
        VoiceScreen(phase, 0f, engine, approval = null, onTap = {}, onAnswer = { _, _ -> }, onExit = {}, extras = extras)
    }

    private val working = ExternalChatState(
        phase = ExternalPhase.Working(System.currentTimeMillis() - 80_000),
        transcript = ExternalTranscript(listOf(ExternalItem.User("u0", "Make the login screen remember the last email", 0)), next = 1),
        steering = ExternalSteering.NONE,
        queue = listOf(ExternalQueued("q1", "Also add a test for the empty email case", 1), ExternalQueued("q2", "and update the changelog", 2)),
    )

    private val options = listOf(
        AcpPermissionOption("once", "Allow once", AcpOptionKind.ALLOW_ONCE),
        AcpPermissionOption("always", "Always allow", AcpOptionKind.ALLOW_ALWAYS),
        AcpPermissionOption("no", "Reject", AcpOptionKind.REJECT_ONCE),
    )

    private fun permission(title: String) = ExternalPermission(3, AcpToolCall("t3", title, AcpToolKind.EXECUTE, input = "{\"command\":\"$title\"}"), options)

    @Test
    fun workingWithAWaitingMessage() {
        val waiting = queuedRows(working)
        voice(
            "agent-voice-working-waiting",
            VoicePhase.Working("Running a command"),
            VoiceExtras(
                agentName = name,
                card = { VoiceWaiting(waiting.first(), waiting.size, name, onSendNow = {}) },
                status = { VoiceStop(stopping = false, onStop = {}) },
            ),
        )
    }

    @Test
    fun permissionOnAShortScreen() {
        // A phone on its side: the whole screen scrolls, so the orb, Stop, the card and End voice mode are all reachable.
        val p = permission("./gradlew :app:testDebugUnitTest")
        snap("agent-voice-permission-landscape", heightDp = LANDSCAPE_HEIGHT_DP, variants = listOf(Variant.Light700)) {
            VoiceScreen(
                VoicePhase.TapScreen(words.permissionReason), 0f, engine, approval = null, onTap = {}, onAnswer = { _, _ -> }, onExit = {},
                extras = VoiceExtras(agentName = name, asking = true, card = { PermissionCard(p, name) { _, _ -> } }, status = { VoiceStop(stopping = false, onStop = {}) }),
            )
        }
    }

    @Test
    fun permission() {
        val p = permission("./gradlew :app:testDebugUnitTest")
        voice(
            "agent-voice-permission",
            VoicePhase.TapScreen(words.permissionReason),
            VoiceExtras(agentName = name, asking = true, card = { PermissionCard(p, name) { _, _ -> } }, status = { VoiceStop(stopping = false, onStop = {}) }),
        )
    }

    /** At 200% font the whole screen scrolls: the card, its buttons and End voice mode are all in reach. */
    @Test
    fun permissionAtLargeFont() {
        val p = permission("rm -rf build && ./gradlew clean assembleDebug --stacktrace --no-daemon")
        voice(
            "agent-voice-permission-large-font",
            VoicePhase.Listening("", ListenFor.DENY),
            VoiceExtras(agentName = name, asking = true, card = { PermissionCard(p, name) { _, _ -> } }, status = { VoiceStop(stopping = false, onStop = {}) }),
            variants = listOf(Variant.Font200),
        )
    }

    @Test
    fun questionWithAFilledAnswer() {
        val q = ExternalQuestion(
            1,
            AcpElicitation(
                AcpElicitation.Mode.FORM, "Which database should the app use?", sessionId = "s1",
                fields = listOf(
                    AcpElicitField.Choice("question_0", "Database", options = listOf(AcpElicitOption("pg", "PostgreSQL"), AcpElicitOption("sqlite", "SQLite"))),
                    AcpElicitField.Text("question_0_custom", "Other"),
                ),
            ),
        )
        voice(
            "agent-voice-question-filled",
            VoicePhase.TapScreen(words.fillReason),
            VoiceExtras(
                agentName = name,
                asking = true,
                card = { ExternalQuestionCard(q, name, ExternalQuestionActions(), suggested = VoiceSuggestion(1, VoiceFill(mapOf("question_0" to AcpElicitValue.Text("pg")), "PostgreSQL", setOf("question_0_custom")))) },
            ),
        )
    }

    @Test
    fun signedOut() {
        val block = agentBlock(ExternalPhase.SignIn(emptyList(), null), name)!!
        voice("agent-voice-signed-out", VoicePhase.Failed(block.reason, block.fix), VoiceExtras(agentName = name))
    }

    @Test
    fun endedWithReconnect() {
        val block = agentBlock(ExternalPhase.Offline(ExternalProblem.Exited(1, "")), name)!!
        voice("agent-voice-ended", VoicePhase.Failed(block.reason, block.fix), VoiceExtras(agentName = name))
    }

    private companion object {
        /** A phone in landscape. */
        const val LANDSCAPE_HEIGHT_DP = 360
    }
}
