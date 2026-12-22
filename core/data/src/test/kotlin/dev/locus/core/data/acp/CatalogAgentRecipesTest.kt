package dev.locus.core.data.acp

import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a Linux update puts back ([CatalogAgentRecipes]): the agents that install, and Antigravity, withdrawn from the
 * phone (#780), whose copy the home kept is linked again, never deleted or downloaded. Its script runs in a real shell
 * against a made-up home, with the link's path moved into the test's folder.
 */
class CatalogAgentRecipesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val graph = TestGraph(scope)
    private val recipes = CatalogAgentRecipes(graph.linux)
    private val agy = AgentCatalog.builtIn.first { it.id == "antigravity-acp" }

    @After
    fun cleanup() = scope.cancel()

    @Test
    fun `Antigravity's recipe is its relink, the others' their install`() {
        assertEquals(agy.phoneRestore, recipes.script("antigravity-acp"))
        assertTrue(recipes.script("antigravity-acp")!!.isNotBlank())
        assertEquals(AgentCatalog.builtIn.first { it.id == "claude-acp" }.installScript(), recipes.script("claude-acp"))
        assertEquals("Antigravity", recipes.name("antigravity-acp"))
    }

    @Test
    fun `the relink never deletes or downloads anything`() {
        val script = agy.phoneRestore!!
        assertFalse(Regex("""\brm\b""").containsMatchIn(script), script)
        assertFalse("curl" in script || "wget" in script, script)
        assertTrue("\"\$HOME/.locus-agents/agy/antigravity\"" in script && "ln -sf" in script && "/usr/local/bin/agy" in script, script)
    }

    @Test
    fun `an Antigravity still in the home is linked again, untouched`() {
        val home = tmp.newFolder("home")
        val binary = File(home, ".locus-agents/agy/antigravity").apply { parentFile.mkdirs(); writeText("#!/bin/sh\necho agy\n"); setExecutable(true) }
        val other = File(home, ".locus-agents/agy/data").apply { writeText("kept") }
        val link = File(tmp.root, "bin/agy")
        val (code, _) = restore(home, link)
        assertEquals(0, code)
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals(binary.canonicalPath, link.canonicalPath)
        assertEquals("#!/bin/sh\necho agy\n", binary.readText())
        assertTrue(binary.canExecute())
        assertEquals("kept", other.readText())
        assertEquals(setOf("antigravity", "data"), binary.parentFile.list()!!.toSet())
        // Run again (a second update): the same link, nothing else.
        assertEquals(0, restore(home, link).first)
        assertEquals(binary.canonicalPath, link.canonicalPath)
    }

    @Test
    fun `with no Antigravity in the home the relink fails, saying so, and creates nothing`() {
        val home = tmp.newFolder("home")
        val link = File(tmp.root, "bin/agy")
        val (code, stderr) = restore(home, link)
        assertNotEquals(0, code)
        assertTrue(stderr.isNotBlank())
        assertFalse(File(home, ".locus-agents").exists())
        assertFalse(link.exists() || Files.isSymbolicLink(link.toPath()))
        assertEquals(emptyList(), home.list()!!.toList())
    }

    @Test
    fun `an update finds Antigravity where it's installed, with the agents that install`() = runBlocking {
        val bin = tmp.newFolder("path")
        listOf("agy", "opencode").forEach { File(bin, it).apply { writeText("#!/bin/sh\n"); setExecutable(true) } }
        graph.linux.runOnHost { command, _ ->
            ProcessBuilder("/bin/sh", "-c", command).apply { environment()["PATH"] = bin.path }
        }
        assertEquals(listOf("opencode", "antigravity-acp"), recipes.installed())
    }

    @Test
    fun `a look at Linux that failed never says Antigravity can't be on the phone`() = runBlocking {
        val bin = tmp.newFolder("path")
        File(bin, "agy").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
        var broken = true
        graph.linux.runOnHost { command, _ ->
            ProcessBuilder("/bin/sh", "-c", if (broken) "exit 1" else command).apply { environment()["PATH"] = "${bin.path}:/usr/bin:/bin" }
        }
        val statuses = graph.externalAgents.statuses.map { it["antigravity-acp"] }
        graph.externalAgents.refresh()
        assertNull(withTimeoutOrNull(2_000) { statuses.first { it == AgentPhoneStatus.DESKTOP_ONLY } }, "Linux didn't answer: nothing is known")
        broken = false
        graph.externalAgents.refresh()
        val found = withTimeoutOrNull(20_000) { statuses.first { it != AgentPhoneStatus.CHECKING } }
        assertTrue(found != null && found != AgentPhoneStatus.DESKTOP_ONLY, "found once Linux answers: $found")
    }

    /** Runs Antigravity's relink in [home] with its link at [link]: the exit code and what it wrote to stderr. */
    private fun restore(home: File, link: File): Pair<Int, String> {
        link.parentFile.mkdirs()
        val script = agy.phoneRestore!!.replace("/usr/local/bin/agy", link.path)
        val process = ProcessBuilder("sh", "-c", script)
            .apply {
                environment().clear()
                environment()["HOME"] = home.path
                environment()["PATH"] = "/usr/bin:/bin"
            }
            .start()
        process.inputStream.readBytes()
        val stderr = process.errorStream.bufferedReader().readText()
        return process.waitFor() to stderr
    }
}
