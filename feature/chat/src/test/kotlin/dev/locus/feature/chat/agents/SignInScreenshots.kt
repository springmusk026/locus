package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.AgentSignIns
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.acp.LoginPrompt
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/** Signing an agent in without the terminal (docs/design/external-agents.md, "Signing in"), and a chat whose agent hung. */
class SignInScreenshots : ScreenshotTest() {
    private val all = listOf(Variant.Light360, Variant.Dark360, Variant.Font200)
    private fun spec(id: String) = AgentCatalog.find(id, emptyList())!!
    private val codex = spec("codex-acp")
    private val claude = spec("claude-acp")
    private val antigravity = spec("antigravity-acp")
    private val copilot = spec("github-copilot-cli")

    private val claudeUrl = "https://claude.ai/oauth/authorize?code=true&client_id=9d1c8a&response_type=code&redirect_uri=https%3A%2F%2Fplatform.claude.com%2Foauth%2Fcode%2Fcallback"

    @Test
    fun starting() = snap("signin-starting", variants = all) { SignInSheet(codex, AgentSignIn("codex-acp"), SignInActions()) }

    @Test
    fun deviceCode() = snap("signin-device-code", heightDp = 1000, variants = all) {
        SignInSheet(codex, AgentSignIn("codex-acp", AgentSignIn.Phase.Waiting, LoginPrompt("https://auth.openai.com/codex/device", "ABCD-EFGH")), SignInActions())
    }

    @Test
    fun paste() = snap("signin-paste", heightDp = 1000, variants = all) {
        SignInSheet(claude, AgentSignIn("claude-acp", AgentSignIn.Phase.Waiting, LoginPrompt(claudeUrl, wantsCode = true)), SignInActions())
    }

    @Test
    fun pasteChecking() = snap("signin-paste-checking", heightDp = 1000, variants = listOf(Variant.Light360)) {
        SignInSheet(antigravity, AgentSignIn("antigravity-acp", AgentSignIn.Phase.Waiting, LoginPrompt("https://accounts.google.com/o/oauth2/auth?access_type=offline&client_id=1071006060591", wantsCode = true), submitted = true), SignInActions())
    }

    @Test
    fun pasteRefused() = snap("signin-paste-refused", heightDp = 1000, variants = listOf(Variant.Light360, Variant.Dark360)) {
        SignInSheet(claude, AgentSignIn("claude-acp", AgentSignIn.Phase.Waiting, LoginPrompt(claudeUrl, wantsCode = true), refused = true), SignInActions())
    }

    @Test
    fun browser() = snap("signin-browser", heightDp = 1000, variants = listOf(Variant.Light360, Variant.Dark360)) {
        SignInSheet(codex, AgentSignIn("codex-acp", AgentSignIn.Phase.Waiting, LoginPrompt("https://auth.openai.com/oauth/authorize?response_type=code")), SignInActions())
    }

    @Test
    fun question() = snap("signin-question", heightDp = 1000, variants = listOf(Variant.Light360, Variant.Dark360)) {
        SignInSheet(
            copilot,
            AgentSignIn("github-copilot-cli", AgentSignIn.Phase.Waiting, LoginPrompt(question = "No keyring found. Store the token in plain text in ~/.copilot/config.json? (y/N)")),
            SignInActions(),
        )
    }

    @Test
    fun verifying() = snap("signin-verifying", variants = listOf(Variant.Light360, Variant.Dark360)) {
        SignInSheet(codex, AgentSignIn("codex-acp", AgentSignIn.Phase.Verifying), SignInActions())
    }

    @Test
    fun signedIn() = snap("signin-done", variants = all) { SignInSheet(codex, AgentSignIn("codex-acp", AgentSignIn.Phase.SignedIn), SignInActions()) }

    @Test
    fun failed() = snap("signin-failed", heightDp = 1100, variants = all) {
        SignInSheet(
            codex,
            AgentSignIn(
                "codex-acp",
                AgentSignIn.Phase.Failed("Error logging in with device code: device auth failed with status 403 Forbidden", 1),
                output = "Welcome to Codex [v0.174.0]\nOpenAI's command-line coding agent\nError logging in with device code: device auth failed with status 403 Forbidden",
            ),
            SignInActions(),
        )
    }

    @Test
    fun crashed() = snap("signin-crashed", heightDp = 1100, variants = listOf(Variant.Light360, Variant.Dark360)) {
        SignInSheet(
            antigravity,
            AgentSignIn(
                "antigravity-acp",
                AgentSignIn.Phase.Failed("Error: Command failed: copilot terminated by signal SIGABRT", 1, crash = "SIGABRT"),
                output = "Error: Command failed: copilot terminated by signal SIGABRT\nTypeError: x.cliUserArgs is not a function\n    at file:///root/.cache/copilot/pkg/index.js:1:2",
            ),
            SignInActions(),
        )
    }

    @Test
    fun timedOut() = snap("signin-timed-out", variants = listOf(Variant.Light360, Variant.Dark360)) {
        SignInSheet(codex, AgentSignIn("codex-acp", AgentSignIn.Phase.Failed(AgentSignIns.TIMED_OUT)), SignInActions())
    }

    @Test
    fun cancelled() = snap("signin-cancelled", variants = listOf(Variant.Light360, Variant.Dark360)) {
        SignInSheet(codex, AgentSignIn("codex-acp", AgentSignIn.Phase.Cancelled), SignInActions())
    }

    @Test
    fun machine() = snap("signin-machine", heightDp = 900, variants = all) {
        MachineSignInSheet(codex, "mac-mini", onTryAgain = {}, onDismiss = {})
    }

    private val phone = ExternalChatHeader("hi", codex, ExternalWhere.Phone("projects/garden-app"))
    private val waiting = ExternalTranscript().user("hi", 0)
    private val codexLog = "2026-12-07T09:14:02Z WARN codex_core::auth: Reloading auth\n" +
        "2026-12-07T09:14:02Z INFO waiting to resolve remote control preference until authentication is available error=remote control requires ChatGPT authentication\n" +
        "2026-12-07T09:14:03Z WARN codex_core::auth: Reloading auth"

    /** The owner's bug, fixed: a session that never opened is a timeout with Retry and the agent's output, not "Opening the session…" forever. */
    @Test
    fun chatTimeout() = snap("external-timeout", variants = all) {
        val state = ExternalChatState(phase = ExternalPhase.Offline(ExternalProblem.Timeout(codexLog, "session/new")), transcript = waiting.notice(ExternalItem.Notice.Kind.ENDED))
        ExternalChatScreen(phone, true, state, emptyMap(), null, ExternalChatActions())
    }

    /** The same agent, not signed in: the chat asks for a sign-in and keeps the message (the sheet is closed here, to show the banner). */
    @Test
    fun chatNeedsSignIn() = snap("external-needs-sign-in", variants = all) {
        val state = ExternalChatState(phase = ExternalPhase.SignIn(emptyList(), null, ExternalPhase.SignIn.Why.TIMED_OUT, codexLog), transcript = waiting, queued = "hi")
        ExternalChatScreen(phone, true, state, emptyMap(), null, ExternalChatActions(), signInSheet = false)
    }

    @Test
    fun chatNoCredential() = snap("external-no-credential", variants = listOf(Variant.Light360, Variant.Dark360)) {
        val state = ExternalChatState(phase = ExternalPhase.SignIn(emptyList(), null, ExternalPhase.SignIn.Why.NO_CREDENTIAL), transcript = waiting, queued = "hi")
        ExternalChatScreen(phone, true, state, emptyMap(), null, ExternalChatActions(), signInSheet = false)
    }

    /** In place: the sheet opens over the chat by itself. */
    @Test
    fun chatSignInSheet() = snap("external-sign-in-sheet", heightDp = 1000, variants = listOf(Variant.Light360, Variant.Dark360)) {
        val state = ExternalChatState(phase = ExternalPhase.SignIn(emptyList(), null, ExternalPhase.SignIn.Why.NO_CREDENTIAL), transcript = waiting, queued = "hi")
        ExternalChatScreen(phone, true, state, emptyMap(), null, ExternalChatActions(), AgentSignIn("codex-acp", AgentSignIn.Phase.Waiting, LoginPrompt("https://auth.openai.com/codex/device", "ABCD-EFGH")))
    }

    @Test
    fun agentOutput() = snap("external-agent-output", heightDp = 1000, variants = listOf(Variant.Light360, Variant.Dark360)) {
        val state = ExternalChatState(phase = ExternalPhase.Offline(ExternalProblem.Timeout(codexLog, "session/new")), transcript = waiting)
        ExternalChatScreen(phone, true, state, emptyMap(), null, ExternalChatActions(), initialOutput = true)
    }
}
