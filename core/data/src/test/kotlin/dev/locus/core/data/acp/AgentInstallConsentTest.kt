package dev.locus.core.data.acp

import dev.locus.core.model.AppSettings
import dev.locus.core.model.LinuxConsent
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A coding agent's install downloads third-party npm code, so it goes through the Linux install notice
 * like Linux itself, including for someone who set up Linux before the notice existed (docs/design/linux-setup.md, "Consent").
 */
class AgentInstallConsentTest {
    private val agent = AgentCatalog.builtIn.first { it.installScript() != null }.id

    private fun TestScope.graph(consent: Int) = TestGraph(backgroundScope, AppSettings(linuxConsentVersion = consent))

    @Test
    fun `with Linux set up before the notice, the first agent install asks, and Not now installs nothing`() = runTest {
        val agents = graph(consent = 0).externalAgents
        agents.install(agent)
        runCurrent()
        assertEquals(agent, agents.installConsentAsking.value)
        assertNull(agents.install.value)

        agents.dismissInstallConsent()
        runCurrent()
        assertNull(agents.installConsentAsking.value)
        assertNull(agents.install.value)
    }

    @Test
    fun `accepting the notice starts the install and is remembered`() = runTest {
        val g = graph(consent = 0)
        val agents = g.externalAgents
        agents.install(agent)
        runCurrent()
        agents.acceptInstallConsent()
        runCurrent()
        assertNull(agents.installConsentAsking.value)
        assertEquals(agent, assertNotNull(agents.install.value).agentId)
        assertEquals(LinuxConsent.VERSION, g.settingsRepository.current().linuxConsentVersion)
    }

    @Test
    fun `once accepted, an agent install starts without asking`() = runTest {
        val agents = graph(consent = LinuxConsent.VERSION).externalAgents
        agents.install(agent)
        runCurrent()
        assertNull(agents.installConsentAsking.value)
        assertEquals(agent, assertNotNull(agents.install.value).agentId)
    }
}
