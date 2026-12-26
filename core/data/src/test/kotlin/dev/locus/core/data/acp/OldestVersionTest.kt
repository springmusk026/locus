package dev.locus.core.data.acp

import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Agents older than the oldest version that keeps working (docs/design/external-agents.md, "Versions that stop working"). */
class OldestVersionTest {
    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val oldest = assertNotNull(claude.oldest)

    @Test
    fun `Claude's adapter is too old before the release with the SDK the vendor asks for`() {
        assertTrue(oldest.isAfter("0.117.1"))
        assertTrue(oldest.isAfter("v0.60.0"))
        assertFalse(oldest.isAfter("0.118.0"))
        assertFalse(oldest.isAfter("0.120.1"))
    }

    @Test
    fun `an unknown version, or one that can't be read, is never called too old`() {
        listOf(null, "", "unknown", "dev", "0.x").forEach { assertFalse(oldest.isAfter(it), "$it") }
    }

    @Test
    fun `it has begun on the day itself`() {
        assertFalse(oldest.begun(LocalDate.of(2027, 2, 15)))
        assertTrue(oldest.begun(LocalDate.of(2027, 2, 16)))
    }

    @Test
    fun `the version Locus installs on the phone is new enough`() {
        val installed = assertNotNull(Regex("/v(\\d+\\.\\d+\\.\\d+)/").find(claude.phoneInstall.orEmpty().last().command)).groupValues[1]
        assertFalse(oldest.isAfter(installed), installed)
    }

    @Test
    fun `a version is a line of its own in what the program prints`() {
        assertEquals("0.118.1", AgentVersion.of("0.118.1\n"))
        assertEquals("v1.2.3-beta.1", AgentVersion.of("warning: x 9.9\n v1.2.3-beta.1 \n"))
        assertNull(AgentVersion.of("Error: Cannot find module '/usr/lib/node_modules/x@0.1.2/index.js'"))
        assertNull(AgentVersion.of(""))
    }

    @Test
    fun `the program is asked until it's new enough, and only where its version matters`() = runTest {
        val asked = mutableListOf<String>()
        var says: String? = "0.117.1"
        val versions = PhoneAgentVersions { asked += it.id; says }
        val present = listOf(claude, AgentCatalog.builtIn.first { it.id == "codex-acp" })
        versions.look(present)
        assertEquals(mapOf("claude-acp" to "0.117.1"), versions.states.value)
        says = "0.118.1"
        versions.look(present)
        versions.look(present)
        assertEquals(listOf("claude-acp", "claude-acp"), asked)
        assertEquals("0.118.1", versions.states.value["claude-acp"])
    }

    @Test
    fun `no answer leaves it unknown, and an agent that's gone is forgotten`() = runTest {
        val versions = PhoneAgentVersions { null }
        versions.look(listOf(claude))
        assertEquals(emptyMap(), versions.states.value)
        versions.heard("claude-acp", "0.117.1")
        versions.look(emptyList())
        assertEquals(emptyMap(), versions.states.value)
    }
}
