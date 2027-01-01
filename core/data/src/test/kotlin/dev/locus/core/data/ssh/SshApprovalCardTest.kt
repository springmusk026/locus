package dev.locus.core.data.ssh

import dev.locus.core.data.repository.SavedSshMachines
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.SshHost
import dev.locus.core.remote.sshTools
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The SSH and SFTP cards show where a call really goes, `user@host:port`, beside the alias in their line (#709). */
class SshApprovalCardTest {
    @Test
    fun `every SSH and SFTP card that asks shows the machine's user, host and port`() = runTest {
        val graph = TestGraph(backgroundScope)
        graph.settingsRepository.saveSshHost(SshHost("h1", "sandbox", "10.0.0.5", 2222, "dev", fingerprint = "SHA256:a"), null, null, null)
        graph.settingsRepository.saveSshHost(SshHost("h2", "prod", "prod.example", 22, "deploy", fingerprint = "SHA256:b"), null, null, null)
        val tools = sshTools(graph.ssh, SavedSshMachines(graph.settingsRepository), graph.workspace).associateBy { it.spec.name }
        for (name in listOf("ssh_exec", "ssh_job_start", "ssh_job_stop", "sftp_download", "sftp_upload")) {
            val row = tools.getValue(name).preview(buildJsonObject { put("host", "Prod") })!!.rows.single()
            assertEquals(ApprovalPhrase.ROW_MACHINE, row.labelText?.phrase, name)
            assertEquals("deploy@prod.example:22", row.value, name)
        }
        assertEquals("dev@10.0.0.5:2222", tools.getValue("ssh_exec").preview(buildJsonObject { put("host", "sandbox") })!!.rows.single().value)
        // A name no machine has: nothing to show (the call fails when it runs).
        assertNull(tools.getValue("ssh_exec").preview(buildJsonObject { put("host", "other") }))
    }
}
