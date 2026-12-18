package dev.locus.core.data.remote

import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProjectPolicy
import dev.locus.core.model.ProjectRemote
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A project whose commands run on an SSH machine (#574): those calls are commands on that machine, so they are held
 * to the SSH tools' approvals too, whatever run_command is set to for the phone (Autonomous allows it).
 */
class RemoteCommandPolicyTest {
    private val remote = mapOf("p1" to ProjectRemote("h1", "/home/me/locus/app"))
    private val autonomous = AppSettings(
        projectRemotes = remote,
        toolPolicies = mapOf("run_command" to ToolPolicy.ALLOW, "linux_service_start" to ToolPolicy.ALLOW),
    )

    private fun TestGraph.policy(tool: String, settings: AppSettings, project: String?) =
        tools.policy(tools.registry[tool]!!, settings, project)

    @Test
    fun `a project's commands that run on a machine ask as commands on that machine do`() = runTest {
        val g = TestGraph(backgroundScope, autonomous)
        assertEquals(ToolPolicy.ASK, g.policy("run_command", autonomous, "p1"))
        assertEquals(ToolPolicy.ASK, g.policy("linux_service_start", autonomous, "p1"))
        // Stopping a service there is a command there too, though on the phone it runs on its own.
        assertEquals(ToolPolicy.ASK, g.policy("linux_service_stop", autonomous, "p1"))
        // Reading a service's log there is like checking a job: it follows ssh_job_status.
        assertEquals(ToolPolicy.ALLOW, g.policy("linux_service_log", autonomous, "p1"))
    }

    @Test
    fun `on the phone, or once the user lets machine commands run, the tool's own setting applies`() = runTest {
        val g = TestGraph(backgroundScope, autonomous)
        assertEquals(ToolPolicy.ALLOW, g.policy("run_command", autonomous, null))
        assertEquals(ToolPolicy.ALLOW, g.policy("run_command", autonomous, "p2"))
        val machinesAllowed = autonomous.copy(toolPolicies = autonomous.toolPolicies + ("ssh_exec" to ToolPolicy.ALLOW))
        assertEquals(ToolPolicy.ALLOW, g.policy("run_command", machinesAllowed, "p1"))
        // Never looser than the tool's own setting.
        val runDenied = machinesAllowed.copy(toolPolicies = machinesAllowed.toolPolicies + ("run_command" to ToolPolicy.DENY))
        assertEquals(ToolPolicy.DENY, g.policy("run_command", runDenied, "p1"))
    }

    @Test
    fun `a command refused because ssh_exec is turned off says so, not that run_command is`() = runTest {
        val g = TestGraph(backgroundScope, autonomous)
        val sshDenied = autonomous.copy(toolPolicies = autonomous.toolPolicies + ("ssh_exec" to ToolPolicy.DENY))
        val runCommand = g.tools.registry["run_command"]!!
        // Stricter wins: Deny on the machine holds for the project's routed commands.
        assertEquals(ToolPolicy.DENY, g.policy("run_command", sshDenied, "p1"))
        val why = g.tools.routedDenial(runCommand, sshDenied, "p1")
        assertEquals(
            "in this project run_command runs on the project's SSH machine, so it follows ssh_exec, which is turned off in Settings → Permissions",
            why,
        )
        // On the phone run_command still runs, and nothing needs explaining there.
        assertEquals(ToolPolicy.ALLOW, g.policy("run_command", sshDenied, null))
        assertEquals(null, g.tools.routedDenial(runCommand, sshDenied, null))
        assertEquals(null, g.tools.routedDenial(runCommand, sshDenied, "p2"))
        // run_command turned off itself: its own setting is the reason, worded as before.
        val bothDenied = sshDenied.copy(toolPolicies = sshDenied.toolPolicies + ("run_command" to ToolPolicy.DENY))
        assertEquals(null, g.tools.routedDenial(runCommand, bothDenied, "p1"))
        // ssh_exec only asks: nothing is refused.
        assertEquals(null, g.tools.routedDenial(runCommand, autonomous, "p1"))
    }

    @Test
    fun `a denial by the project's own ssh_exec setting names the project's permissions`() = runTest {
        val g = TestGraph(backgroundScope, autonomous)
        val runCommand = g.tools.registry["run_command"]!!
        val projectDenied = autonomous.copy(projectPolicies = mapOf("p1" to ProjectPolicy(toolPolicies = mapOf("ssh_exec" to ToolPolicy.DENY))))
        assertEquals(ToolPolicy.DENY, g.policy("run_command", projectDenied, "p1"))
        assertEquals(
            "in this project run_command runs on the project's SSH machine, so it follows ssh_exec, which is set to Deny in this project's permissions",
            g.tools.routedDenial(runCommand, projectDenied, "p1"),
        )
        // Denied in Settings and again in the project: the global setting is the one to change first.
        val both = projectDenied.copy(toolPolicies = projectDenied.toolPolicies + ("ssh_exec" to ToolPolicy.DENY))
        assertTrue("Settings → Permissions" in g.tools.routedDenial(runCommand, both, "p1")!!)
    }
}
