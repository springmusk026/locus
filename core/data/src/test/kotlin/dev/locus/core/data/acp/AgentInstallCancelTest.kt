package dev.locus.core.data.acp

import dev.locus.core.model.AppSettings
import dev.locus.core.model.LinuxConsent
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Cancelling an agent's install stops its program at once, whatever it was doing (docs/design/external-agents.md, "Install"). */
class AgentInstallCancelTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun `Cancel stops a program that says nothing and doesn't end, and the next install can start`() = runBlocking<Unit> {
        val agents = TestGraph(scope, AppSettings(linuxConsentVersion = LinuxConsent.VERSION)).externalAgents
        val programs = java.util.concurrent.CopyOnWriteArrayList<Process>()
        agents.installs = InstallPrograms(
            start = { ProcessBuilder("sh", "-c", "echo working; exec sleep 60").start().also { programs += it } },
            // Until it has ended, as stopPiped does.
            stop = { it.destroy(); it.waitFor() },
        )
        val id = AgentCatalog.builtIn.first { it.installScript() != null }.id
        agents.install(id)
        withTimeout(LIMIT) { agents.install.first { it?.log?.contains("working") == true } }

        agents.cancelInstall()
        val end = withTimeout(LIMIT) { agents.install.first { it?.running == false } }
        assertEquals(AgentInstall.Result.CANCELLED, end?.result)
        assertFalse(programs.single().isAlive)

        withTimeout(LIMIT) { while (programs.size < 2) { agents.install(id); kotlinx.coroutines.delay(20) } }
        agents.cancelInstall()
        withTimeout(LIMIT) { agents.install.first { it?.running == false } }
        assertTrue(programs.none { it.isAlive })
    }

    private companion object {
        const val LIMIT = 10_000L
    }
}
