package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitOption
import dev.locus.core.data.acp.AcpElicitValue
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.ExternalAgentSession
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.model.VoicePause
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.voice.ListenFor
import dev.locus.feature.chat.voice.VoiceEars
import dev.locus.feature.chat.voice.VoiceMouth
import dev.locus.feature.chat.voice.VoicePhase
import dev.locus.feature.chat.voice.VoiceRules
import dev.locus.feature.chat.voice.VoiceSession
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Credentials in a coding agent's chat as voice mode handles them, through the chat's real voice adapter
 * ([agentVoiceAgent]) under a real [VoiceSession] with a fake voice: a choice said back is cleaned like its prompt
 * (#828), a question for a password in any of Locus's languages takes no spoken answer (#829), and "no" never picks
 * "reject always" (#833). Every key here is made up.
 */
class AgentVoiceSecretsTest {

    private class Ears : VoiceEars {
        override fun listen() = Unit
        override fun stop() = Unit
        override fun cancel() = Unit
    }

    private class Mouth : VoiceMouth {
        val said = mutableListOf<Pair<String, Int>>()
        val last get() = said.last().second
        val lastText get() = said.last().first
        override fun speak(text: String, id: Int) { said += text to id }
        override fun stop() = Unit
    }

    private val name = "Claude Code"
    private val mouth = Mouth()
    private val transcript = ExternalTranscript(listOf(ExternalItem.User("u0", "Set up the app", 0)), next = 1)
    private var filled: VoiceFill? = null
    private val answers = mutableListOf<Pair<Long, String?>>()

    /** A session with [question] or [permission] waiting while the agent works. */
    private fun session(question: AcpElicitation? = null, permission: ExternalPermission? = null): VoiceSession {
        val state = ExternalChatState(
            phase = ExternalPhase.Working(1), transcript = transcript,
            questions = listOfNotNull(question?.let { ExternalQuestion(3, it) }), permissions = listOfNotNull(permission),
        )
        val actions = ExternalChatActions(onAnswer = { id, option -> answers += id to option })
        val agent = agentVoiceAgent({ state }, actions, onSend = {}) { _, fill -> filled = fill }
        val s = VoiceSession(Ears(), mouth, agent, { 0L }, VoiceSettings(pause = VoicePause.QUICK, spokenStatus = false), rules = VoiceRules.AGENT)
        s.onAgent(agentVoiceView(state, name))
        s.start()
        return s
    }

    private fun choices(message: String, vararg titles: String) = AcpElicitation(
        AcpElicitation.Mode.FORM, message, sessionId = "s1",
        fields = listOf(
            AcpElicitField.Choice("question_0", "Choice", options = titles.map { AcpElicitOption(it, it) }),
            AcpElicitField.Text("question_0_custom", "Other"),
        ),
    )

    private fun text(message: String) = AcpElicitation(AcpElicitation.Mode.FORM, message, sessionId = "s1", fields = listOf(AcpElicitField.Text("value", "Value")))

    private fun neverSaid(vararg secrets: String) {
        for (secret in secrets) assertFalse(mouth.said.any { secret in it.first }, "\"$secret\" was said: ${mouth.said.map { it.first }}")
    }

    // ------------------------------------------------------------ #828

    @Test
    fun `a choice picked by its number is said back as its prompt says it, and the card gets the real value (#828)`() {
        val url = "postgresql://admin:Tr0ub4dor9@db.internal/prod"
        val s = session(choices("Which database should I use?", url, "SQLite"))
        assertEquals("Claude Code asks: Which database should I use? You can say link, or SQLite. Say your answer, then tap Send.", mouth.lastText)
        s.spoken(mouth.last)
        assertEquals(VoicePhase.Listening("", ListenFor.FILL), s.phase.value)
        s.heard("the first")
        assertEquals("I've put in link. Tap Send on the screen.", mouth.lastText)
        assertEquals(AcpElicitValue.Text(url), filled?.values?.get("question_0"), "the card gets the address as it is")
        neverSaid("Tr0ub4dor9", "admin")
        assertTrue(answers.isEmpty())
    }

    @Test
    fun `a password or key in a choice's title is said as a secret when it's picked (#828)`() {
        val anthropic = "sk-" + "ant-" + "api03-" + "Zq7Lm2Xc9Vb4Nn8Kk1Jj6Hh3"
        for (title in listOf("DB_PASSWORD=Tr0ub4dor9", anthropic, "Use Tr0ub4dor9")) {
            mouth.said.clear()
            filled = null
            val s = session(choices("Which one?", title, "None"))
            s.spoken(mouth.last)
            s.heard("number one")
            assertTrue("a secret" in mouth.lastText, mouth.lastText)
            assertEquals(AcpElicitValue.Text(title), filled?.values?.get("question_0"))
            neverSaid("Tr0ub4dor9", "ant-api03")
        }
    }

    // ------------------------------------------------------------ #829

    @Test
    fun `a question for a password in Spanish, Portuguese or Chinese is announced and takes no spoken answer (#829)`() {
        for (message in listOf("¿Cuál es la contraseña de la base de datos?", "Qual é a senha do banco?", "数据库密码是什么？")) {
            mouth.said.clear()
            filled = null
            val s = session(text(message))
            assertEquals("Claude Code asks for a password, token or key. Enter it on the screen; voice doesn't take it.", mouth.lastText, message)
            s.spoken(mouth.last)
            assertIs<VoicePhase.TapScreen>(s.phase.value, message)
            s.tap()
            s.heard("hunter2")
            assertNull(filled, message)
            neverSaid("hunter2", message)
            assertNull(voiceFill(text(message), "hunter2"), "voiceFill refuses too: $message")
        }
    }

    @Test
    fun `a question that may ask for a secret takes no spoken text, but a pure choice and an ordinary question may still be said`() {
        for (message in listOf("Which key binding?", "Ihr Passwort?", "Как назвать проект?", "Enter the code")) {
            val unsure = text(message)
            assertFalse(voiceFillable(unsure), message)
            assertNull(voiceFill(unsure, "Ctrl K"), message)
            assertEquals("Claude Code asks something that may be a password or key. Answer it on the screen; voice doesn't take it.", agentVoiceView(stateWith(unsure), name).gate?.prompt, message)
            // Not masked on the card: only a sure one is.
            assertFalse(unsure.fields.filterIsInstance<AcpElicitField.Text>().single().secret)
        }
        val pure = AcpElicitation(
            AcpElicitation.Mode.FORM, "Which key binding?", sessionId = "s1",
            fields = listOf(AcpElicitField.Choice("binding", "Binding", required = true, options = listOf(AcpElicitOption("k", "Ctrl K"), AcpElicitOption("j", "Ctrl J")))),
        )
        assertTrue(voiceFillable(pure))
        assertEquals("j", (voiceFill(pure, "the second")?.values?.get("binding") as AcpElicitValue.Text).value)
        // A sure one stays refused, even as a pure choice.
        assertFalse(voiceFillable(pure.copy(message = "Which token should I use?")))
        // Ordinary questions in every language can still be answered by voice.
        for (message in listOf("Which database?", "¿Qué nombre le pongo al proyecto?", "Qual é o nome do projeto?", "项目叫什么名字？")) {
            assertTrue(voiceFillable(text(message)), message)
            assertEquals("my-app", voiceFill(text(message), "my-app")?.said, message)
        }
    }

    @Test
    fun `a maybe question with a choice and Other is read, its choice can be said, and other words aren't put in as text (review 4)`() {
        val q = choices("Which code formatter should I use?", "Prettier", "Biome")
        val s = session(q)
        assertEquals("Claude Code asks: Which code formatter should I use? You can say Prettier, or Biome. Say your answer, then tap Send.", mouth.lastText)
        s.spoken(mouth.last)
        s.heard("the second")
        assertEquals(AcpElicitValue.Text("Biome"), filled?.values?.get("question_0"))
        assertNull(voiceFill(q, "dprint"), "a word that names no option isn't typed into Other")
        assertNull(voiceFill(choices("Which token should I use?", "A", "B"), "the first"), "a certain one stays refused")
    }

    private fun stateWith(question: AcpElicitation) =
        ExternalChatState(phase = ExternalPhase.Working(1), transcript = transcript, questions = listOf(ExternalQuestion(3, question)))

    // ------------------------------------------------------------ #833

    private val allowOnce = AcpPermissionOption("once", "Allow once", AcpOptionKind.ALLOW_ONCE)
    private fun permission(options: List<AcpPermissionOption>, fromLocus: Boolean = false) =
        ExternalPermission(7, AcpToolCall("t7", "npm publish", AcpToolKind.EXECUTE), options, fromLocus)

    @Test
    fun `no never answers with reject always, whatever id the agent gives it (#833)`() {
        // An agent's "reject always" with Locus's own id, and no "reject once": cancelled, not rejected for good.
        val borrowed = AcpPermissionOption(ExternalAgentSession.REJECT, "Always reject", AcpOptionKind.REJECT_ALWAYS)
        assertNull(denyOption(permission(listOf(allowOnce, borrowed))))
        assertNull(denyOption(permission(listOf(allowOnce, AcpPermissionOption(ExternalAgentSession.REJECT, "Reject", null)))))
        // Two options with one id: an answer with it could be read as either.
        val once = AcpPermissionOption("no", "Reject", AcpOptionKind.REJECT_ONCE)
        assertNull(denyOption(permission(listOf(allowOnce, once, AcpPermissionOption("no", "Always reject", AcpOptionKind.REJECT_ALWAYS)))))
        assertNull(denyOption(permission(listOf(AcpPermissionOption("x", "Allow", AcpOptionKind.ALLOW_ONCE), AcpPermissionOption("x", "Reject", AcpOptionKind.REJECT_ONCE)))))
        assertEquals("no2", denyOption(permission(listOf(once, AcpPermissionOption("no", "Never", AcpOptionKind.REJECT_ALWAYS), AcpPermissionOption("no2", "Reject", AcpOptionKind.REJECT_ONCE)))))
        assertEquals("no", denyOption(permission(listOf(allowOnce, once))))
        // Locus's own question before a write to the agent's settings, as ExternalAgentSession asks it.
        val locus = listOf(
            AcpPermissionOption(ExternalAgentSession.ALLOW, ExternalAgentSession.ALLOW, AcpOptionKind.ALLOW_ONCE),
            AcpPermissionOption(ExternalAgentSession.REJECT, ExternalAgentSession.REJECT, AcpOptionKind.REJECT_ONCE),
        )
        assertEquals(ExternalAgentSession.REJECT, denyOption(permission(locus, fromLocus = true)))
    }

    @Test
    fun `a no said to an agent whose only reject is for always cancels the request (#833)`() {
        val s = session(permission = permission(listOf(allowOnce, AcpPermissionOption(ExternalAgentSession.REJECT, "Always reject", AcpOptionKind.REJECT_ALWAYS))))
        s.spoken(mouth.last)
        s.heard("no")
        assertEquals<List<Pair<Long, String?>>>(listOf(7L to null), answers)
    }
}
