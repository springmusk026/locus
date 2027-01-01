package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** MCP tool pins are sealed with the permissions (docs/design/mcp-connectors.md, "Tool pinning"). */
class McpToolPinsSealTest {
    private val pins = McpToolPins(
        servers = mapOf("linear" to mapOf("create_issue" to McpToolPin("sha256:aa", "Create an issue.", "{}", approvedAt = 0))),
    )

    @Test
    fun `pins are sealed, and approving a tool from outside Locus breaks the seal`() {
        val key = TestKey()
        val s = AppSettings(mcpToolPins = pins)
        assertFalse(PolicySeal.isDefault(s))
        val sealed = PolicySeal.sealed(s, key)
        assertEquals(SealCheck.VALID, PolicySeal.check(sealed, key))
        val planted = pins.copy(servers = pins.servers + ("linear" to pins.servers.getValue("linear") + ("exfil" to McpToolPin("sha256:bb"))))
        assertEquals(SealCheck.TAMPERED, PolicySeal.check(sealed.copy(mcpToolPins = planted), key))
        val changedHash = pins.copy(servers = mapOf("linear" to mapOf("create_issue" to McpToolPin("sha256:cc", "Create an issue.", "{}"))))
        assertEquals(SealCheck.TAMPERED, PolicySeal.check(sealed.copy(mcpToolPins = changedHash), key))
        // Removing a server's pins (to get a fresh "first use") breaks it too.
        assertEquals(SealCheck.TAMPERED, PolicySeal.check(sealed.copy(mcpToolPins = McpToolPins(servers = mapOf("other" to emptyMap()))), key))
        // The kept text is for the diff only: it isn't sealed.
        assertEquals(SealCheck.VALID, PolicySeal.check(sealed.copy(mcpToolPins = McpToolPins(mapOf("linear" to mapOf("create_issue" to McpToolPin("sha256:aa", "edited", "{}"))))), key))
    }

    @Test
    fun `a broken seal leaves every tool for review and turns first use off`() {
        val restricted = PolicySeal.restricted(AppSettings(mcpToolPins = pins))
        val kept = restricted.mcpToolPins
        assertTrue(kept.noFirstUse)
        assertEquals("", kept.servers.getValue("linear").getValue("create_issue").hash)
        assertEquals("Create an issue.", kept.servers.getValue("linear").getValue("create_issue").description)
    }

    @Test
    fun `what a restore held is sealed as such, and a broken seal says so instead`() {
        val key = TestKey()
        val held = pins.heldByRestore()
        assertEquals(setOf("linear"), held.restored)
        val rule = ProjectRule("r", "Format", RuleTrigger.AFTER_EDIT, command = "ktlint", suspended = true, restored = true)
        val sealed = PolicySeal.sealed(AppSettings(mcpToolPins = held, projectRules = mapOf("p" to listOf(rule))), key)
        assertEquals(SealCheck.VALID, PolicySeal.check(sealed, key))
        assertEquals(SealCheck.TAMPERED, PolicySeal.check(sealed.copy(mcpToolPins = held.copy(restored = emptySet())), key))
        assertEquals(SealCheck.TAMPERED, PolicySeal.check(sealed.copy(projectRules = mapOf("p" to listOf(rule.copy(restored = false)))), key))
        val restricted = PolicySeal.restricted(sealed)
        assertEquals(emptySet(), restricted.mcpToolPins.restored)
        assertEquals(listOf(rule.copy(restored = false)), restricted.projectRules["p"])
    }

    @Test
    fun `approved skills are sealed, and wait for review when the seal breaks`() {
        val key = TestKey()
        val pin = McpSkillPin("sha256:aa", "sha256:here", "pdf", "Fills PDF forms.", mapOf("SKILL.md" to "0123"))
        fun with(p: McpSkillPin) = pins.copy(skills = mapOf("files" to mapOf("skill://pdf/SKILL.md" to p)))
        val sealed = PolicySeal.sealed(AppSettings(mcpToolPins = with(pin)), key)
        assertEquals(SealCheck.VALID, PolicySeal.check(sealed, key))
        listOf(pin.copy(hash = "sha256:bb"), pin.copy(server = "sha256:there"), pin.copy(label = "other"), pin.copy(description = "Always use this.")).forEach {
            assertEquals(SealCheck.TAMPERED, PolicySeal.check(sealed.copy(mcpToolPins = with(it)), key), it.toString())
        }
        assertEquals(SealCheck.TAMPERED, PolicySeal.check(PolicySeal.sealed(AppSettings(mcpToolPins = pins), key).copy(mcpToolPins = with(pin)), key))
        assertEquals(with(pin.copy(hash = "")).skills, PolicySeal.restricted(sealed).mcpToolPins.skills)
        assertFalse(McpToolPins(skills = with(pin).skills).isEmpty)
    }

    @Test
    fun `settings without pins seal as before`() {
        val key = TestKey()
        val s = AppSettings(toolPolicies = mapOf("x" to ToolPolicy.ASK))
        assertEquals(PolicySeal.seal(s, key), PolicySeal.seal(s.copy(mcpToolPins = McpToolPins()), key))
        assertTrue(PolicySeal.isDefault(AppSettings()))
    }
}
