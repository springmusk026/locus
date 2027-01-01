package dev.locus.feature.onboarding

import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolResult
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolReach
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PermissionProfileTest {
    private fun tool(name: String, risk: ToolRisk, default: ToolPolicy? = null, reach: ToolReach? = null) = object : Tool {
        override val spec = ToolSpec(name, "", JsonObject(emptyMap()))
        override val risk = risk
        override val defaultPolicy = default ?: super.defaultPolicy
        override val reach = reach ?: super.reach
        override fun describe(args: JsonObject) = name
        override suspend fun execute(args: JsonObject) = ToolResult("")
    }

    private val tools = listOf(
        tool("read_file", ToolRisk.READ),
        tool("write_file", ToolRisk.WRITE),
        tool("browser_open", ToolRisk.NETWORK, ToolPolicy.ALLOW),
        tool("run_command", ToolRisk.EXECUTE),
        tool("ssh_exec", ToolRisk.EXECUTE, reach = ToolReach.MACHINE),
        tool("blocked", ToolRisk.WRITE, ToolPolicy.DENY),
    )

    @Test
    fun `balanced clears every override`() {
        assertEquals(emptyMap(), PermissionProfile.Balanced.overrides(tools))
    }

    @Test
    fun `careful asks for anything that is not a plain read`() {
        assertEquals(mapOf("browser_open" to ToolPolicy.ASK), PermissionProfile.Careful.overrides(tools))
    }

    @Test
    fun `autonomous allows most but keeps remote machines and denials`() {
        assertEquals(
            mapOf("write_file" to ToolPolicy.ALLOW, "run_command" to ToolPolicy.ALLOW),
            PermissionProfile.Autonomous.overrides(tools),
        )
    }

    @Test
    fun `careful asks for reads that leave the phone, and only those`() {
        val reads = listOf(
            tool("read_file", ToolRisk.READ),
            tool("email_list", ToolRisk.READ, reach = ToolReach.INTERNET),
            tool("ssh_job_status", ToolRisk.READ, reach = ToolReach.MACHINE),
        )
        assertEquals(mapOf("email_list" to ToolPolicy.ASK, "ssh_job_status" to ToolPolicy.ASK), PermissionProfile.Careful.overrides(reads))
    }

    @Test
    fun `autonomous goes by what a tool reaches, not its name`() {
        val tools = listOf(
            tool("sftp_upload", ToolRisk.EXECUTE, reach = ToolReach.MACHINE),
            tool("ssh_hosts", ToolRisk.READ),
            tool("shell", ToolRisk.EXECUTE),
        )
        assertEquals(mapOf("shell" to ToolPolicy.ALLOW), PermissionProfile.Autonomous.overrides(tools))
    }

    /** The app's real tools (#574): each profile does what its summary in onboarding says. */
    @Test
    fun `with the real tools, careful asks for mail, servers and machines and autonomous leaves machines asking`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings())
        val all = g.tools.registry.all
        val careful = PermissionProfile.Careful.overrides(all)
        for (name in listOf("email_list", "email_read", "mcp_list_tools", "mcp_read_resource", "ssh_job_status", "browser_back", "weather", "wikipedia", "web_search")) {
            assertEquals(ToolPolicy.ASK, careful[name], "Careful asks before $name")
        }
        // What runs on its own under Careful reads only what's on the phone.
        val onItsOwn = all.filter { (careful[it.spec.name] ?: it.defaultPolicy) == ToolPolicy.ALLOW }
        assertTrue(onItsOwn.all { it.risk == ToolRisk.READ && it.reach == ToolReach.PHONE }, onItsOwn.map { it.spec.name }.toString())
        assertTrue(onItsOwn.any { it.spec.name == "read_file" } && onItsOwn.any { it.spec.name == "memory_read" })

        val autonomous = PermissionProfile.Autonomous.overrides(all)
        val machine = all.filter { it.spec.name.startsWith("ssh_") || it.spec.name.startsWith("sftp_") }.filter { it.spec.name != "ssh_hosts" }
        assertTrue(machine.isNotEmpty())
        assertTrue(machine.all { it.reach == ToolReach.MACHINE && it.spec.name !in autonomous }, machine.map { it.spec.name }.toString())
        assertEquals(ToolPolicy.ALLOW, autonomous["run_command"])
    }
}
