package dev.locus.core.agent

import dev.locus.core.agent.integrations.Integrations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The privacy map names the host each integration sends to ([dev.locus.core.agent.integrations.Integration.host]).
 * The host must be the one the tools really call, so it's checked against the integrations' code.
 */
class IntegrationHostsTest {

    private val code = File("src/main/kotlin/dev/locus/core/agent/integrations").walk()
        .filter { it.isFile && it.extension == "kt" }
        .joinToString("\n") { it.readText() }

    @Test
    fun `every fixed host is one the integrations' code calls`() {
        val fixed = Integrations.all.filter { it.host != null }
        assertTrue(fixed.isNotEmpty())
        fixed.forEach { assertTrue("${it.id}: https://${it.host} isn't in the code", "https://${it.host}" in code) }
    }

    @Test
    fun `services on the user's own server have no fixed host`() {
        val own = Integrations.all.filter { it.host == null }.map { it.id }.toSet()
        assertEquals(setOf("ntfy", "gotify", "matrix", "webhook", "email"), own)
    }
}
