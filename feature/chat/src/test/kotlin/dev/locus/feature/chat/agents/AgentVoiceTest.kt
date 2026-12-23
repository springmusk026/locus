package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitOption
import dev.locus.core.data.acp.AcpElicitValue
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.AcpLocation
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.ExternalAgentSession
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalCutOff
import dev.locus.core.data.acp.ExternalFailure
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.acp.ExternalQueued
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.feature.chat.voice.GateKind
import dev.locus.feature.chat.voice.VoiceFix
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A coding agent's chat as voice mode reads it ([agentVoiceView], docs/design/voice-mode.md, "Coding-agent chats"). */
class AgentVoiceTest {

    private val name = "Claude Code"

    private fun state(vararg items: ExternalItem, phase: ExternalPhase = ExternalPhase.Ready) =
        ExternalChatState(phase = phase, transcript = ExternalTranscript(items.toList()))

    private fun user(key: String = "u1") = ExternalItem.User(key, "fix it", 0)

    private fun tool(key: String, kind: AcpToolKind, status: AcpToolStatus = AcpToolStatus.COMPLETED, path: String? = null, at: String? = null) =
        ExternalItem.Tool(
            key,
            AcpToolCall(
                key, "Title of $key", kind, status,
                content = listOfNotNull(path?.let { AcpToolContent.Diff(it, "a", "b") }),
                locations = listOfNotNull(at?.let { AcpLocation(it) }),
            ),
        )

    // ------------------------------------------------------------ the reply

    @Test
    fun `the reply is the agent's last message, its paths said as file names, then what changed`() {
        val view = agentVoiceView(
            state(
                user(),
                ExternalItem.Agent("a0", "Let me look at the tests first."),
                tool("c1", AcpToolKind.EDIT, path = "/workspace/feature/chat/src/Foo.kt"),
                tool("c2", AcpToolKind.EDIT, at = "app/src/Bar.kt"),
                tool("c3", AcpToolKind.EDIT, path = "/workspace/feature/chat/src/Foo.kt"),
                tool("c4", AcpToolKind.EDIT, status = AcpToolStatus.FAILED, path = "docs/Nope.md"),
                ExternalItem.Agent("a1", "Fixed `feature/chat/src/Foo.kt:12`.\n\n```kotlin\nval x = 1\n```"),
            ),
            name,
        )
        assertEquals("a1", view.replyKey)
        assertEquals("Fixed Foo.kt. It changed 2 files; they're on the screen.", view.replyText)
        assertFalse(view.running)
        assertNull(view.gate)
        assertNull(view.blocked)
        assertNull(view.approval, "a coding agent's chat has no Locus approvals")
    }

    @Test
    fun `code, tables and diffs left out are said to be on the screen`() {
        val view = agentVoiceView(state(user(), ExternalItem.Agent("a1", "Here's the fix:\n\n```diff\n-a\n+b\n```\n\n| a | b |\n|---|---|\n| 1 | 2 |")), name)
        assertEquals("Here's the fix: There's code on the screen.", view.replyText)
        val only = agentVoiceView(state(user(), ExternalItem.Agent("a1", "```\nls\n```")), name)
        assertEquals("Done. The answer is on the screen.", only.replyText)
    }

    @Test
    fun `the reply of the turn before the one running says what that turn changed`() {
        val items = listOf(
            user("u1"),
            tool("c1", AcpToolKind.EDIT, path = "a/b/One.kt"),
            ExternalItem.Agent("a1", "Done."),
            user("u2"),
            tool("c2", AcpToolKind.EDIT, path = "a/b/Two.kt", status = AcpToolStatus.IN_PROGRESS),
            tool("c3", AcpToolKind.EDIT, path = "a/b/Three.kt"),
        )
        val view = agentVoiceView(state(*items.toTypedArray(), phase = ExternalPhase.Working(since = 7)), name)
        assertEquals("Done. It changed a file; it's on the screen.", view.replyText)
        assertEquals("Editing 2 files", view.activity)
        assertEquals(7L, view.turn)
        assertTrue(view.running)
    }

    // ------------------------------------------------------------ status

    @Test
    fun `status comes from the running tool's kind, never its title`() {
        val running = agentVoiceView(state(user(), tool("c1", AcpToolKind.EXECUTE, AcpToolStatus.IN_PROGRESS), phase = ExternalPhase.Working(1)), name)
        assertEquals("Running a command", running.activity)
        val single = agentVoiceView(state(user(), tool("c1", AcpToolKind.EDIT, AcpToolStatus.PENDING, path = "x/y/A.kt"), phase = ExternalPhase.Working(1)), name)
        assertEquals("Editing a file", single.activity)
        val idle = agentVoiceView(state(user(), tool("c1", AcpToolKind.READ), phase = ExternalPhase.Working(1)), name)
        assertNull(idle.activity, "no tool running: voice says Thinking")
        assertEquals("Stopping", agentVoiceView(state(user(), phase = ExternalPhase.Working(1, stopping = true)), name).activity)
        val starting = agentVoiceView(state(user(), phase = ExternalPhase.Connecting(ExternalPhase.Connecting.Step.STARTING)).copy(queued = "hi"), name)
        assertEquals("Starting Claude Code", starting.activity)
        assertTrue(starting.running, "a message waiting for the agent to start runs")
        assertNull(starting.blocked)
    }

    // ------------------------------------------------------------ how a turn ended

    @Test
    fun `a turn that ended without a reply says how`() {
        fun ended(kind: ExternalItem.Notice.Kind, s: ExternalChatState.() -> ExternalChatState = { this }) =
            agentVoiceView(state(user(), ExternalItem.Agent("a1", "Half"), ExternalItem.Notice("n1", kind, "detail")).s(), name).ending
        assertEquals("Stopped.", ended(ExternalItem.Notice.Kind.STOPPED))
        assertEquals(
            "Stopped. What you said meanwhile wasn't sent; it goes with your next message.",
            ended(ExternalItem.Notice.Kind.STOPPED) { copy(queueHeld = true, queue = listOf(ExternalQueued("q1", "and the docs", 0))) },
        )
        assertEquals("Claude Code refused to go on.", ended(ExternalItem.Notice.Kind.REFUSED))
        assertEquals("Claude Code hit its limit before it finished.", ended(ExternalItem.Notice.Kind.LIMIT))
        assertEquals(
            "Claude Code couldn't finish. Overloaded, try later.",
            ended(ExternalItem.Notice.Kind.FAILED) { copy(failed = ExternalFailure("Overloaded, try later (request_id: req_123abc)", "fix it")) },
        )
        assertNull(ended(ExternalItem.Notice.Kind.RESUMED))
        assertNull(agentVoiceView(state(user(), ExternalItem.Agent("a1", "Done.")), name).ending)
    }

    // ------------------------------------------------------------ blocked

    @Test
    fun `an agent that can't take a message is blocked, with what helps`() {
        assertEquals(VoiceFix.CHAT, agentBlock(ExternalPhase.SignIn(emptyList(), null), name)?.fix)
        assertEquals("Claude Code isn't signed in. Go back to the chat to sign in.", agentBlock(ExternalPhase.SignIn(emptyList(), null), name)?.reason)
        assertEquals(VoiceFix.RECONNECT, agentBlock(ExternalPhase.Offline(ExternalProblem.Exited(1, "")), name)?.fix)
        assertEquals(VoiceFix.RECONNECT, agentBlock(ExternalPhase.Offline(ExternalProblem.SshDropped), name)?.fix)
        assertEquals(VoiceFix.RECONNECT, agentBlock(ExternalPhase.Offline(ExternalProblem.Timeout("")), name)?.fix)
        assertEquals(VoiceFix.CHAT, agentBlock(ExternalPhase.Offline(ExternalProblem.NotInstalled(null)), name)?.fix)
        assertEquals(VoiceFix.CHAT, agentBlock(ExternalPhase.Offline(ExternalProblem.Version(2)), name)?.fix)
        // Not started yet, starting, ready or working: a message waits for it.
        assertNull(agentBlock(ExternalPhase.Offline(), name))
        assertNull(agentBlock(ExternalPhase.Connecting(ExternalPhase.Connecting.Step.HANDSHAKE), name))
        assertNull(agentBlock(ExternalPhase.Ready, name))
        assertNull(agentBlock(ExternalPhase.Working(1), name))
    }

    // ------------------------------------------------------------ permissions

    private val allowOnce = AcpPermissionOption("once", "Allow once", AcpOptionKind.ALLOW_ONCE)
    private val always = AcpPermissionOption("always", "Always allow", AcpOptionKind.ALLOW_ALWAYS)
    private val rejectAlways = AcpPermissionOption("never", "Never", AcpOptionKind.REJECT_ALWAYS)
    private val reject = AcpPermissionOption("no", "Reject", AcpOptionKind.REJECT_ONCE)

    private fun permission(title: String = "npm test", kind: AcpToolKind = AcpToolKind.EXECUTE, options: List<AcpPermissionOption> = listOf(allowOnce, always, rejectAlways, reject), fromLocus: Boolean = false) =
        ExternalPermission(4, AcpToolCall("t4", title, kind), options, fromLocus)

    @Test
    fun `a permission is a gate voice can only refuse, said by its kind and title`() {
        val gate = agentVoiceView(state(user(), phase = ExternalPhase.Working(1)).copy(permissions = listOf(permission())), name).gate
        assertNotNull(gate)
        assertEquals(GateKind.PERMISSION, gate.kind)
        assertFalse(gate.fillable)
        assertEquals("Claude Code asks to run: npm test. To refuse, say no. Allowing needs a tap on the screen.", gate.prompt)
        assertEquals(
            "Claude Code asks to edit Foo.kt. To refuse, say no. Allowing needs a tap on the screen.",
            permissionPrompt(permission("`/workspace/feature/chat/src/Foo.kt`", AcpToolKind.EDIT), name),
        )
        assertEquals(
            "Locus asks before changing Claude Code's settings: Write settings.json. To refuse, say no. Allowing needs a tap on the screen.",
            permissionPrompt(permission("Write **~/.claude/settings.json**", AcpToolKind.EDIT, fromLocus = true), name),
        )
    }

    @Test
    fun `a long command is cut near 140 characters`() {
        val long = "npm run " + (1..60).joinToString(" ") { "step$it" }
        val prompt = permissionPrompt(permission(long), name)
        val what = prompt.removePrefix("Claude Code asks to run: ").substringBefore(". To refuse")
        assertTrue(what.length <= 141, what)
        assertTrue(what.endsWith("…"), what)
    }

    @Test
    fun `refusing by voice picks reject once, never reject always, else cancels`() {
        assertEquals("no", denyOption(permission()))
        assertNull(denyOption(permission(options = listOf(allowOnce, rejectAlways))))
        val locus = permission(
            options = listOf(AcpPermissionOption(ExternalAgentSession.ALLOW, "Allow", null), AcpPermissionOption(ExternalAgentSession.REJECT, "Deny", null)),
            fromLocus = true,
        )
        assertEquals(ExternalAgentSession.REJECT, denyOption(locus))
    }

    @Test
    fun `the first permission comes before any question`() {
        val s = state(user(), phase = ExternalPhase.Working(1)).copy(permissions = listOf(permission()), questions = listOf(ExternalQuestion(1, claude)))
        assertEquals(GateKind.PERMISSION, agentVoiceView(s, name).gate?.kind)
        assertEquals(permissionKey(permission()), agentVoiceView(s, name).gate?.key)
    }

    // ------------------------------------------------------------ questions

    /** Claude's AskUserQuestion: a titled single choice and an optional "Other" text. */
    private val claude = AcpElicitation(
        AcpElicitation.Mode.FORM, "Which database?", sessionId = "s1",
        fields = listOf(
            AcpElicitField.Choice("question_0", "Database", options = listOf(AcpElicitOption("pg", "PostgreSQL"), AcpElicitOption("sqlite", "SQLite"), AcpElicitOption("mongo", "MongoDB"))),
            AcpElicitField.Text("question_0_custom", "Other", maxLength = 20),
        ),
    )

    private fun question(request: AcpElicitation) =
        agentVoiceView(state(user(), phase = ExternalPhase.Working(1)).copy(questions = listOf(ExternalQuestion(9, request))), name).gate!!

    @Test
    fun `a question with one choice is read with its choices and can be filled in`() {
        val gate = question(claude)
        assertEquals(GateKind.QUESTION, gate.kind)
        assertTrue(gate.fillable)
        assertEquals("Claude Code asks: Which database? You can say PostgreSQL, SQLite, or MongoDB. Say your answer, then tap Send.", gate.prompt)
    }

    @Test
    fun `links, secrets and longer forms are only announced`() {
        val link = question(AcpElicitation(AcpElicitation.Mode.URL, "Sign in at https://evil.example.com/login", sessionId = "s1", url = "https://evil.example.com/login", elicitationId = "e1"))
        assertFalse(link.fillable)
        assertEquals("Claude Code asks you to open a link. It's on the screen.", link.prompt)
        assertFalse("example" in link.prompt)
        val secret = question(AcpElicitation(AcpElicitation.Mode.FORM, "Your API key?", sessionId = "s1", fields = listOf(AcpElicitField.Text("api_key", "API key"))))
        assertFalse(secret.fillable)
        assertTrue("password, token or key" in secret.prompt, secret.prompt)
        val longer = question(
            AcpElicitation(
                AcpElicitation.Mode.FORM, "Set up the project", sessionId = "s1",
                fields = listOf(AcpElicitField.Text("name", required = true), AcpElicitField.Number("port", required = true)),
            ),
        )
        assertFalse(longer.fillable)
        assertEquals("Claude Code asks: Set up the project. Answer it on the screen.", longer.prompt)
    }

    @Test
    fun `a spoken answer names a choice by its words or its number, else goes in the text field`() {
        fun filled(said: String) = voiceFill(claude, said)
        assertEquals(VoiceFill(mapOf("question_0" to AcpElicitValue.Text("pg")), "PostgreSQL", cleared = setOf("question_0_custom")), filled("PostgreSQL."))
        assertEquals("PostgreSQL", filled("postgres")?.said)
        assertEquals("SQLite", filled("I'll take SQLite please")?.said)
        assertEquals("SQLite", filled("two")?.said)
        assertEquals("SQLite", filled("2")?.said)
        assertEquals("SQLite", filled("the second one")?.said)
        assertEquals("MongoDB", filled("third")?.said)
        // Not a choice: Claude's "Other" text.
        assertEquals(VoiceFill(mapOf("question_0_custom" to AcpElicitValue.Text("MySQL")), "MySQL", cleared = setOf("question_0")), filled("MySQL"))
        // Too long for "Other": nothing fits.
        assertNull(filled("a database that I haven't decided on yet"))
    }

    @Test
    fun `two choices that fit equally are neither`() {
        val options = listOf(AcpElicitOption("a", "Postgres 15"), AcpElicitOption("b", "Postgres 16"))
        assertNull(matchChoice(options, "postgres"))
        assertEquals("b", matchChoice(options, "Postgres 16")?.value)
        assertEquals("a", matchChoice(options, "the first")?.value)
        assertNull(matchChoice(options, "the fifth"))
        assertNull(matchChoice(options, ""))
        assertEquals(2, ordinal("number two"))
        assertNull(ordinal("two three"))
    }

    @Test
    fun `a choice alone or a text alone can be filled, a form with a secret never`() {
        val choiceOnly = AcpElicitation(AcpElicitation.Mode.FORM, "?", sessionId = "s1", fields = listOf(AcpElicitField.Choice("c", required = true, options = listOf(AcpElicitOption("y", "Yes"), AcpElicitOption("n", "No")))))
        assertTrue(voiceFillable(choiceOnly))
        assertNull(voiceFill(choiceOnly, "maybe"), "no text field to put it in")
        val textOnly = AcpElicitation(AcpElicitation.Mode.FORM, "Branch name?", sessionId = "s1", fields = listOf(AcpElicitField.Text("branch", required = true)))
        assertEquals("fix-login", voiceFill(textOnly, " fix-login ")?.said)
        val withSecret = claude.copy(fields = claude.fields + AcpElicitField.Text("token", "Access token"))
        assertFalse(voiceFillable(withSecret))
        assertNull(voiceFill(withSecret, "PostgreSQL"))
        assertFalse(voiceFillable(claude.copy(mode = AcpElicitation.Mode.URL, url = "https://x.org", elicitationId = "e")))
    }

    // ------------------------------------------------------------ review fixes

    @Test
    fun `the permission prompt ends with the tap, not with the word that refuses`() {
        val prompt = permissionPrompt(permission(), name)
        assertTrue(prompt.endsWith("To refuse, say no. Allowing needs a tap on the screen."), prompt)
    }

    @Test
    fun `credentials are never said, in a permission, a question, a reply or an error`() {
        val secret = "john.doe2024"
        val title = permissionPrompt(permission("export DB_PASSWORD=$secret && npm run deploy"), name)
        assertFalse(secret in title, title)
        assertTrue("a secret" in title, title)
        val q = question(claude.copy(message = "Use password=$secret for the admin?"))
        assertFalse(secret in q.prompt, q.prompt)
        val options = claude.copy(fields = listOf(AcpElicitField.Choice("c", options = listOf(AcpElicitOption("a", "DB_PASSWORD=$secret"), AcpElicitOption("b", "No")))))
        assertFalse(secret in question(options).prompt)
        val reply = agentVoiceView(state(user(), ExternalItem.Agent("a1", "Set `DB_PASSWORD=$secret` in .env and it works.")), name).replyText!!
        assertFalse(secret in reply, reply)
        val failed = agentVoiceView(
            state(user(), ExternalItem.Notice("n1", ExternalItem.Notice.Kind.FAILED)).copy(failed = ExternalFailure("Login failed for password=$secret", "fix it")),
            name,
        ).ending!!
        assertFalse(secret in failed, failed)
        // The card still shows the command as it is: only what's said changes.
        assertTrue(secret in permission("export DB_PASSWORD=$secret").call.title)
    }

    @Test
    fun `a turn that goes on while the connection is down is running, and voice says it's reconnecting`() {
        val away = agentVoiceView(state(user(), phase = ExternalPhase.Working(0)).copy(away = true), name)
        assertTrue(away.running)
        assertEquals("Reconnecting to Claude Code", away.activity)
        assertEquals(VoiceFix.RECONNECT, agentBlock(ExternalPhase.Offline(ExternalProblem.SshAway(null)), name)?.fix)
    }

    @Test
    fun `addresses in what an agent says are said as link`() {
        val reply = agentVoiceView(state(user(), ExternalItem.Agent("a1", "Pushed to git@github.com:me/app.git, see ssh://box/srv/app and www.example.com/docs.")), name).replyText
        assertEquals("Pushed to link, see link and link.", reply)
        val prompt = permissionPrompt(permission("git clone git@github.com:me/app.git", AcpToolKind.EXECUTE), name)
        assertTrue(prompt.startsWith("Claude Code asks to run: git clone link."), prompt)
        assertEquals("Open link now", spokenLine("Open ftp://files.example.com/a/b now"))
    }

    @Test
    fun `a question whose own words ask for a secret is only announced`() {
        val gate = question(AcpElicitation(AcpElicitation.Mode.FORM, "Paste your GitHub token", sessionId = "s1", fields = listOf(AcpElicitField.Text("value", "Value"))))
        assertFalse(gate.fillable)
        assertTrue("password, token or key" in gate.prompt, gate.prompt)
        assertNull(voiceFill(AcpElicitation(AcpElicitation.Mode.FORM, "Your API key?", sessionId = "s1", fields = listOf(AcpElicitField.Text("value"))), "abc123"))
    }

    @Test
    fun `a no never picks a choice by containing it`() {
        val options = listOf(AcpElicitOption("now", "Now"), AcpElicitOption("later", "Later"))
        assertNull(matchChoice(options, "not now"))
        assertNull(matchChoice(options, "don't do it now"))
        assertEquals("now", matchChoice(options, "now")?.value)
        assertEquals("nn", matchChoice(listOf(AcpElicitOption("nn", "Not now"), AcpElicitOption("now", "Now")), "Not now.")?.value)
    }

    @Test
    fun `a fill sets only its own field and empties the other voice field`() {
        val form = claude.copy(fields = claude.fields + AcpElicitField.Bool("urgent", "Urgent"))
        val fill = voiceFill(form, "SQLite")!!
        assertEquals(mapOf("question_0" to AcpElicitValue.Text("sqlite")), fill.values)
        assertEquals(setOf("question_0_custom"), fill.cleared)
        val typed = mapOf("urgent" to AcpElicitValue.Bool(true), "question_0_custom" to AcpElicitValue.Text("MySQL"))
        assertEquals(mapOf("urgent" to AcpElicitValue.Bool(true), "question_0" to AcpElicitValue.Text("sqlite")), VoiceSuggestion(1, fill).applyTo(typed))
    }

    // ------------------------------------------------------------ a dropped SSH connection

    private val reconnecting = ExternalPhase.Connecting(ExternalPhase.Connecting.Step.RECONNECTING)
    private val dropped = arrayOf(user(), ExternalItem.Agent("a1", "Looking at the build."), ExternalItem.Notice("n2", ExternalItem.Notice.Kind.DROPPED))

    @Test
    fun `reconnecting with a cut turn says so and still runs, so voice neither ends the turn nor listens`() {
        val view = agentVoiceView(state(*dropped, phase = reconnecting).copy(cutOff = ExternalCutOff("fix it")), name)
        assertEquals("Reconnecting to Claude Code", view.activity)
        assertTrue(view.running)
        assertNull(view.ending)
        assertNull(view.blocked)
    }

    @Test
    fun `an idle reconnect says so without running`() {
        val view = agentVoiceView(state(user(), ExternalItem.Agent("a1", "Done."), phase = reconnecting), name)
        assertEquals("Reconnecting to Claude Code", view.activity)
        assertFalse(view.running)
    }

    @Test
    fun `once reconnected, or given up, the cut turn ends with the word to check it first`() {
        val words = "The connection dropped during this turn. Check it in the chat before you send it again."
        val back = agentVoiceView(state(*dropped, ExternalItem.Notice("n3", ExternalItem.Notice.Kind.RESUMED)).copy(cutOff = ExternalCutOff("fix it")), name)
        assertFalse(back.running)
        assertEquals(words, back.ending)
        val gaveUp = agentVoiceView(state(*dropped, phase = ExternalPhase.Offline(ExternalProblem.SshDropped)).copy(cutOff = ExternalCutOff("fix it")), name)
        assertEquals(words, gaveUp.ending)
        assertEquals(VoiceFix.RECONNECT, gaveUp.blocked?.fix)
        // Dismissed, it's said no more.
        assertNull(agentVoiceView(state(*dropped, ExternalItem.Notice("n3", ExternalItem.Notice.Kind.RESUMED)), name).ending)
    }
}
