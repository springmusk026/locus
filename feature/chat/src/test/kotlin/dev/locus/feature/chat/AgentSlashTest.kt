package dev.locus.feature.chat

import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.model.CustomAgent
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The agents' `/` words (docs/design/unified-agent-chats.md, "Slash commands"): their words, collisions and what text matches. */
class AgentSlashTest {
    private val builtIn = AgentCatalog.builtIn.filterNot { it.id == "gemini" }
    private fun custom(id: String, name: String) = ExternalAgentSpec.custom(CustomAgent(id, name, "$id acp"))

    private val reserved = AgentShortcuts.reserved(prompts = emptyList())
    private val shortcuts = AgentShortcuts.of(builtIn, reserved)

    @Test
    fun `the built-in agents answer to their own words`() {
        val words = shortcuts.associate { it.agentId to it.words }
        assertEquals(listOf("claude"), words["claude-acp"])
        assertEquals(listOf("codex"), words["codex-acp"])
        assertEquals(listOf("agy", "antigravity"), words["antigravity-acp"])
        assertEquals(listOf("kiro"), words["kiro"])
        assertEquals(listOf("copilot"), words["github-copilot-cli"])
        assertEquals(listOf("opencode"), words["opencode"])
    }

    @Test
    fun `a custom agent's word is its name as a slug`() {
        assertEquals("my-agent", AgentShortcuts.slug("My Agent!"))
        assertEquals("cafe-bot", AgentShortcuts.slug("Café  Bot"))
        assertEquals("", AgentShortcuts.slug("!!!"))
        assertEquals("goose", AgentShortcuts.of(listOf(custom("c1", "Goose")), reserved).single().word)
    }

    @Test
    fun `a custom agent's word is dropped when it collides`() {
        val prompts = AgentShortcuts.reserved(prompts = listOf("Review Code"))
        val agents = builtIn + listOf(
            custom("c1", "Codex"), // a built-in agent's word
            custom("c2", "ACP"), // /acp
            custom("c3", "Compact"), // a Locus command
            custom("c4", "btw"), // /btw
            custom("c5", "Review code"), // a saved prompt
            custom("c6", "Goose"),
            custom("c7", "goose"), // an earlier custom agent's
            custom("c8", "???"), // no word at all
        )

        val customIds = agents.filter { it.custom }.map { it.id }.toSet()
        val got = AgentShortcuts.of(agents, prompts).filter { it.agentId in customIds }

        assertEquals(listOf("c6" to "goose"), got.map { it.agentId to it.word })
    }

    @Test
    fun `a bare slash offers acp, and a prefix offers the agents it starts`() {
        val bare = assertNotNull(AgentShortcuts.match("/", shortcuts))
        assertTrue(bare.acp)
        assertTrue(bare.agents.isEmpty())

        val co = assertNotNull(AgentShortcuts.match("/co", shortcuts))
        assertFalse(co.acp)
        assertEquals(listOf("codex-acp", "github-copilot-cli"), co.agents.map { it.agentId })

        assertEquals(listOf("antigravity-acp"), AgentShortcuts.match("/ANTI", shortcuts)?.agents?.map { it.agentId })
        assertTrue(AgentShortcuts.match("/ac", shortcuts)!!.acp)
        assertNull(AgentShortcuts.match("/zzz", shortcuts))
    }

    @Test
    fun `a word then text picks that agent and keeps the text as the draft`() {
        val m = assertNotNull(AgentShortcuts.match("/codex fix the build\nplease", shortcuts))
        assertEquals(listOf("codex-acp"), m.agents.map { it.agentId })
        assertEquals("fix the build\nplease", m.draft)
        assertEquals("look", AgentShortcuts.match("/agy  look ", shortcuts)?.draft)
        assertNull(AgentShortcuts.match("/compact now", shortcuts))
    }

    @Test
    fun `acp with a query matches words and names, keeping the rest`() {
        val names = builtIn.associate { it.id to it.name }
        val m = assertNotNull(AgentShortcuts.match("/acp cl fix it", shortcuts, names))
        assertEquals(listOf("claude-acp"), m.agents.map { it.agentId })
        assertEquals("fix it", m.draft)
        assertEquals(listOf("github-copilot-cli"), AgentShortcuts.match("/acp github", shortcuts, names)?.agents?.map { it.agentId })
        assertEquals(shortcuts, AgentShortcuts.match("/acp ", shortcuts, names)?.agents)
    }

    @Test
    fun `in an agent chat acp lists every agent, unless acp is the agent's own command`() {
        val all = assertNotNull(AgentShortcuts.match("/acp", shortcuts, acpLists = true))
        assertEquals(shortcuts, all.agents)
        assertFalse(all.acp)

        assertNull(AgentShortcuts.match("/acp", shortcuts, acpLists = true, acpFree = false))
        assertNull(AgentShortcuts.match("/acp cl", shortcuts, acpFree = false))
        // Without acpLists (a Locus chat) `/acp` is the row that opens the sheet.
        assertTrue(AgentShortcuts.match("/acp", shortcuts)!!.acp)
    }
}
