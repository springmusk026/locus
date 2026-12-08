package dev.locus.core.data.acp

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Reading vendors' login prompts (docs/design/external-agents.md, "Signing in"). Each sample says where
 * it comes from: verbatim from the vendor's source, from its docs, or rebuilt from those where neither
 * prints it whole.
 */
class LoginOutputTest {
    /**
     * Verbatim: Codex's device_code_prompt (openai/codex@d280a50, codex-rs/login/src/device_code_auth.rs
     * L149-L157), with its colours; the code as in its own test (device_code_auth_tests.rs).
     */
    private val codex = "\nWelcome to Codex [v\u001B[90m0.174.0\u001B[0m]\n\u001B[90mOpenAI's command-line coding agent\u001B[0m\n" +
        "\nFollow these steps to sign in with ChatGPT using device code authorization:\n" +
        "\n1. Open this link in your browser and sign in to your account\n   \u001B[94mhttps://auth.openai.com/codex/device\u001B[0m\n" +
        "\n2. Enter this one-time code \u001B[90m(expires in 15 minutes)\u001B[0m\n   \u001B[94mABCD-EFGH\u001B[0m\n" +
        "\n\u001B[90mContinue only if you started this login in Codex. If a website or another person gave you this code, cancel.\u001B[0m\n\n"

    /** Verbatim: Gemini CLI's authWithUserCode (google-gemini/gemini-cli@47337ee, packages/core/src/code_assist/oauth2.ts L273, L454-L458, L484). */
    private val gemini = "\u001B[2J\u001B[HPlease visit the following URL to authorize the application:\n\n" +
        "https://accounts.google.com/o/oauth2/v2/auth?redirect_uri=https%3A%2F%2Fcodeassist.google.com%2Fauthcode&access_type=offline&code_challenge_method=S256&client_id=681255809395.apps.googleusercontent.com\n\n" +
        "Enter the authorization code: "

    /**
     * Rebuilt: Claude Code's source isn't public. The link is an OSC 8 hyperlink (CHANGELOG v2.1.202) and the
     * prompt "Paste code here if prompted" (code.claude.com/docs/en/authentication); the frame around them is a guess.
     */
    private val claude = "Opening browser to sign in…\n\u001B]8;;https://claude.ai/oauth/authorize?code=true&client_id=9d1c&state=xyz\u0007https://claude.ai/oauth/authorize?code=true&client_id=9d1c&state=xyz\u001B]8;;\u0007\n\r\n" +
        "\u001B[2K\u001B[1GPaste code here if prompted > "

    /** Docs: docs.github.com …/authenticate-copilot-cli ("To authenticate, visit … and enter code 1234-5678"). */
    private val copilot = "To authenticate, visit https://github.com/login/device and enter code 1234-5678\nWaiting for authorization...\n"

    /**
     * Strings verbatim from Amazon Q Developer CLI, which Kiro CLI comes from (aws/amazon-q-developer-cli@15cc8f3,
     * crates/chat-cli/src/cli/user.rs L290-L343); the URL is rebuilt (it's the server's verification_uri_complete).
     */
    private val kiro = "\nConfirm the following code in the browser\nCode: \u001B[1mWDJB-MJHT\u001B[0m\n\n" +
        "Open this URL: https://view.awsapps.com/start/#/device?user_code=WDJB-MJHT\n\u001B[?25l⠋ Logging in..."

    @Test
    fun `Codex's device code and link are read through its colours`() {
        val p = LoginOutput.read(codex)
        assertEquals("https://auth.openai.com/codex/device", p.url)
        assertEquals("ABCD-EFGH", p.code)
        assertEquals(LoginPrompt.Flow.DEVICE_CODE, p.flow)
        // "Enter this one-time code" is for the web page: nothing to paste back.
        assertFalse(p.wantsCode)
    }

    @Test
    fun `Gemini's paste-back prompt asks for a code and gives the whole Google link`() {
        val p = LoginOutput.read(gemini)
        assertTrue(p.url!!.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"))
        assertTrue(p.url!!.endsWith("apps.googleusercontent.com"))
        assertNull(p.code)
        assertEquals(LoginPrompt.Flow.PASTE_CODE, p.flow)
    }

    @Test
    fun `Claude's hyperlink keeps its target and the paste prompt is seen`() {
        val p = LoginOutput.read(claude)
        assertEquals("https://claude.ai/oauth/authorize?code=true&client_id=9d1c&state=xyz", p.url)
        assertEquals(LoginPrompt.Flow.PASTE_CODE, p.flow)
    }

    @Test
    fun `Copilot's device line has both on one line, with a numeric code`() {
        val p = LoginOutput.read(copilot)
        assertEquals("https://github.com/login/device", p.url)
        assertEquals("1234-5678", p.code)
    }

    @Test
    fun `Kiro's code and its link with the code in it`() {
        val p = LoginOutput.read(kiro)
        assertEquals("WDJB-MJHT", p.code)
        assertEquals("https://view.awsapps.com/start/#/device?user_code=WDJB-MJHT", p.url)
    }

    @Test
    fun `a link alone is a browser sign-in`() {
        // Verbatim: Codex's browser login (codex-rs/cli/src/login.rs L125-L127); http://localhost is its own server, not a page to open.
        val text = "Starting local login server on http://localhost:1455.\nIf your browser did not open, navigate to this URL to authenticate:\n\n" +
            "https://auth.openai.com/oauth/authorize?response_type=code&client_id=app_X\n\nOn a remote or headless machine? Use `codex login --device-auth` instead.\n"
        val p = LoginOutput.read(text)
        assertEquals("https://auth.openai.com/oauth/authorize?response_type=code&client_id=app_X", p.url)
        assertEquals(LoginPrompt.Flow.BROWSER, p.flow)
    }

    @Test
    fun `nothing yet while the command starts`() {
        assertNull(LoginOutput.read("Starting authorization...\n").flow)
    }

    @Test
    fun `a yes-no question waiting at the end is offered, one already answered isn't`() {
        val asking = copilot + "Store the token in plain text in ~/.copilot/config.json? (y/N) "
        assertEquals("Store the token in plain text in ~/.copilot/config.json? (y/N)", LoginOutput.read(asking).question)
        assertNull(LoginOutput.read("$asking\ny\nWaiting for authorization...\n").question)
    }

    @Test
    fun `refusals of a pasted code are recognised`() {
        // Claude Code's docs (code.claude.com/docs/en/authentication) and Gemini CLI's oauth2.ts L494-L525.
        assertTrue(LoginOutput.refused("That code wasn't accepted"))
        assertTrue(LoginOutput.refused("OAuth error: Invalid code. Please make sure the full code was copied"))
        assertTrue(LoginOutput.refused("\nFailed to authenticate with user code. Retrying...\n"))
        assertFalse(LoginOutput.refused("\r\n"))
        assertFalse(LoginOutput.refused("Login successful."))
    }

    @Test
    fun `trailing punctuation isn't part of the link`() {
        assertEquals("https://example.com/device", LoginOutput.read("Open https://example.com/device.").url)
    }
}
