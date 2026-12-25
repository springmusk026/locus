package dev.locus.core.data.acp

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Copilot's launcher script, run by a real shell against a made-up home, with `echo` in Node's place. */
class CopilotLauncherTest {
    @get:Rule val tmp = TemporaryFolder()

    private val pinned = AgentCatalog.COPILOT.version

    private fun unpacked(version: String) =
        File(tmp.root, ".cache/copilot/pkg/linuxmusl-arm64/$version/index.js").apply { parentFile.mkdirs(); writeText("") }

    /** What the launcher starts, and Copilot's update switch as it sees it. */
    private fun starts(): String {
        val script = AgentCatalog.COPILOT_ON_NODE.substringAfter("<<'LOCUS_EOF'\n").substringBefore("LOCUS_EOF\n")
            .replace("/usr/bin/node", "echo \"\$COPILOT_AUTO_UPDATE\"")
        // A folder with an index.js of its own is never what runs.
        val project = File(tmp.root, "project").apply { mkdirs() }
        File(project, "index.js").writeText("")
        val p = ProcessBuilder("sh", "-c", script, "copilot", "--acp").directory(project).redirectErrorStream(true)
            .apply { environment()["HOME"] = tmp.root.path; environment().remove("COPILOT_AUTO_UPDATE") }.start()
        return p.inputStream.readBytes().decodeToString().trim().also { p.waitFor() }
    }

    @Test
    fun `the pinned version runs, without updating itself, also beside a newer one`() {
        val ours = unpacked(pinned)
        unpacked("9.9.9")
        assertEquals("false $ours --acp", starts())
    }

    @Test
    fun `without the pinned version the newest one runs, and without any npm's loader`() {
        assertTrue(starts().endsWith("/usr/local/lib/node_modules/@github/copilot/npm-loader.js --acp"), starts())
        unpacked("1.0.9")
        val newest = unpacked("1.0.10")
        assertEquals("false $newest --acp", starts())
    }

    @Test
    fun `every start on the phone has updates off, over SSH nothing changes`() {
        val spec = AgentCatalog.builtIn.first { it.id == "github-copilot-cli" }
        assertEquals("export COPILOT_AUTO_UPDATE='false'; copilot --acp", spec.launchCommand(ExternalWhere.Phone("")))
        assertEquals("copilot --acp", spec.launchCommand(ExternalWhere.Ssh("h", "h", "/home/me")))
    }
}
