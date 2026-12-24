package dev.locus.core.data.acp

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** An agent's status on the Agents screen ([ExternalAgents.statusOf]) and what a fresh sign-in check does to old outcomes. */
class AgentStatusTest {
    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val kiro = AgentCatalog.builtIn.first { it.id == "kiro" }

    @Test
    fun `a sign-in check that answered replaces what a chat once saw`() {
        // The phone: a Kiro chat got -32000 (a suspended account, not a sign-in) and the list stayed on Needs sign-in
        // although `kiro-cli whoami` said signed in. The check that answered since wins.
        val old = mapOf("kiro" to AgentPhoneStatus.NEEDS_SIGN_IN, "gemini" to AgentPhoneStatus.NEEDS_SIGN_IN, "codex-acp" to AgentPhoneStatus.READY)
        val fresh = ExternalAgents.fresh(old, mapOf("kiro" to true, "codex-acp" to null))
        assertEquals(mapOf("gemini" to AgentPhoneStatus.NEEDS_SIGN_IN, "codex-acp" to AgentPhoneStatus.READY), fresh)
        assertEquals(AgentPhoneStatus.READY, ExternalAgents.statusOf(kiro, true, false, setOf("kiro-cli"), true, fresh["kiro"]))
    }

    @Test
    fun `an installed agent without a sign-in needs one, and one with is ready`() {
        val installed = setOf("claude-agent-acp")
        assertEquals(AgentPhoneStatus.NEEDS_SIGN_IN, ExternalAgents.statusOf(claude, true, false, installed, false, null))
        assertEquals(AgentPhoneStatus.READY, ExternalAgents.statusOf(claude, true, false, installed, true, null))
        assertEquals(AgentPhoneStatus.INSTALLED, ExternalAgents.statusOf(claude, true, false, installed, null, null))
        assertEquals(AgentPhoneStatus.NOT_INSTALLED, ExternalAgents.statusOf(claude, true, false, emptySet(), null, null))
        assertEquals(AgentPhoneStatus.CHECKING, ExternalAgents.statusOf(claude, true, false, null, null, null))
        assertEquals(AgentPhoneStatus.LINUX_MISSING, ExternalAgents.statusOf(claude, false, false, installed, true, null))
    }

    @Test
    fun `while its check runs an agent keeps its last answer, or shows Checking without one`() {
        val installed = setOf("claude-agent-acp")
        assertEquals(AgentPhoneStatus.CHECKING_SIGN_IN, ExternalAgents.statusOf(claude, true, false, installed, null, null, checking = true))
        assertEquals(AgentPhoneStatus.READY, ExternalAgents.statusOf(claude, true, false, installed, true, null, checking = true))
        assertEquals(AgentPhoneStatus.NEEDS_SIGN_IN, ExternalAgents.statusOf(claude, true, false, installed, false, null, checking = true))
    }

    private val agy = AgentCatalog.builtInFor(x86 = true).first { it.id == "antigravity-acp" }

    @Test
    fun `Antigravity on an ARM phone stands as any agent that installs there`() {
        val arm = AgentCatalog.builtInFor(x86 = false).first { it.id == "antigravity-acp" }
        assertEquals(AgentPhoneStatus.LINUX_MISSING, ExternalAgents.statusOf(arm, false, false, null, null, null))
        assertEquals(AgentPhoneStatus.NOT_INSTALLED, ExternalAgents.statusOf(arm, true, false, emptySet(), null, null))
        assertEquals(AgentPhoneStatus.NEEDS_SIGN_IN, ExternalAgents.statusOf(arm, true, false, setOf("agy"), false, null))
        assertEquals(AgentPhoneStatus.READY, ExternalAgents.statusOf(arm, true, false, setOf("agy"), true, null))
    }

    @Test
    fun `Antigravity, with no build for x86, is SSH only there unless a copy is there, and then as any installed agent`() {
        val installed = setOf("agy")
        // Can't be installed: never Not installed or Linux missing, which would offer an install.
        assertEquals(AgentPhoneStatus.DESKTOP_ONLY, ExternalAgents.statusOf(agy, false, false, installed, true, null))
        assertEquals(AgentPhoneStatus.DESKTOP_ONLY, ExternalAgents.statusOf(agy, true, false, emptySet(), null, null))
        assertEquals(AgentPhoneStatus.DESKTOP_ONLY, ExternalAgents.statusOf(agy, true, false, setOf("claude-agent-acp"), false, AgentPhoneStatus.READY))
        assertEquals(AgentPhoneStatus.CHECKING, ExternalAgents.statusOf(agy, true, false, null, null, null))
        // A copy already in Locus's Linux keeps working.
        assertEquals(AgentPhoneStatus.READY, ExternalAgents.statusOf(agy, true, false, installed, true, null))
        assertEquals(AgentPhoneStatus.NEEDS_SIGN_IN, ExternalAgents.statusOf(agy, true, false, installed, false, null))
        assertEquals(AgentPhoneStatus.INSTALLED, ExternalAgents.statusOf(agy, true, false, installed, null, null))
        assertEquals(AgentPhoneStatus.CHECKING_SIGN_IN, ExternalAgents.statusOf(agy, true, false, installed, null, null, checking = true))
        assertEquals(AgentPhoneStatus.RUNNING, ExternalAgents.statusOf(agy, true, true, installed, true, null))
        assertEquals(AgentPhoneStatus.RUNNING, ExternalAgents.statusOf(agy, true, true, null, null, null))
        // Other agents are as before.
        assertEquals(AgentPhoneStatus.NOT_INSTALLED, ExternalAgents.statusOf(claude, true, false, emptySet(), null, null))
        assertEquals(AgentPhoneStatus.LINUX_MISSING, ExternalAgents.statusOf(claude, false, false, null, null, null))
    }

    private val opencode = AgentCatalog.builtIn.first { it.id == "opencode" }

    @Test
    fun `only OpenCode works without a sign-in`() {
        assertEquals(listOf("opencode"), (AgentCatalog.builtIn + AgentCatalog.legacy).filter { it.signInOptional }.map { it.id })
        // Its check still tells signed in from not.
        assertTrue(opencode.credentialCheck != null)
    }

    @Test
    fun `an agent that needs no sign-in is ready without one, unless a chat asked to sign in`() {
        val installed = setOf("opencode")
        assertEquals(AgentPhoneStatus.READY_NO_SIGN_IN, ExternalAgents.statusOf(opencode, true, false, installed, false, null))
        assertEquals(AgentPhoneStatus.READY_NO_SIGN_IN, ExternalAgents.statusOf(opencode, true, false, installed, false, AgentPhoneStatus.READY))
        // A chat that opened, while the check can't tell, isn't a sign-in: the sheet must not say "signed in".
        assertEquals(AgentPhoneStatus.READY_NO_SIGN_IN, ExternalAgents.statusOf(opencode, true, false, installed, null, AgentPhoneStatus.READY))
        assertEquals(AgentPhoneStatus.NEEDS_SIGN_IN, ExternalAgents.statusOf(opencode, true, false, installed, false, AgentPhoneStatus.NEEDS_SIGN_IN))
        assertEquals(AgentPhoneStatus.READY, ExternalAgents.statusOf(opencode, true, false, installed, true, null))
        // One that needs a sign-in is as before.
        assertEquals(AgentPhoneStatus.NEEDS_SIGN_IN, ExternalAgents.statusOf(claude, true, false, setOf("claude-agent-acp"), false, AgentPhoneStatus.READY))
    }
}
