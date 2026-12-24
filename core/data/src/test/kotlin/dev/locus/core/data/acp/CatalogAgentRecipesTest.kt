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
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a Linux update puts back ([CatalogAgentRecipes]): the agents that install, and Antigravity, whose copy the home
 * kept is linked again rather than downloaded. Its scripts, the install too, run in a real shell against a made-up home,
 * with the link's path moved into the test's folder and `curl` and `uname` stood in for.
 */
class CatalogAgentRecipesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val graph = TestGraph(scope)
    private val recipes = CatalogAgentRecipes(graph.linux)
    private val agy = AgentCatalog.builtInFor(x86 = false).first { it.id == "antigravity-acp" }

    @After
    fun cleanup() = scope.cancel()

    @Test
    fun `Antigravity's recipe tries its relink before its install, the others' is their install`() {
        val script = recipes.script("antigravity-acp")!!
        assertTrue(script.indexOf(agy.phoneRestore!!) in 0 until script.indexOf(agy.installScript()!!), script)
        assertEquals(AgentCatalog.builtIn.first { it.id == "claude-acp" }.installScript(), recipes.script("claude-acp"))
        assertEquals("Antigravity", recipes.name("antigravity-acp"))
        assertNotEquals<Any>(EmptyCoroutineContext, recipes.context("antigravity-acp"))
        assertEquals<Any>(EmptyCoroutineContext, recipes.context("claude-acp"))
    }

    @Test
    fun `a Linux update links the kept copy and never reaches the network`() {
        val home = tmp.newFolder("home")
        oldCopy(home)
        val r = run(recipes.script("antigravity-acp")!!, home, curl = "echo asked >> \"\$HOME/curl.log\"; exit 7")
        assertEquals(0, r.code, r.output)
        assertFalse(File(home, "curl.log").exists())
        assertEquals("old", agyOutput(home))
    }

    @Test
    fun `with no copy kept a Linux update installs it`() {
        val home = tmp.newFolder("home")
        val r = run(recipes.script("antigravity-acp")!!, home, archive = archive("echo 1.6.4"))
        assertEquals(0, r.code, r.output)
        assertEquals("1.6.4", agyOutput(home))
    }

    @Test
    fun `an install checks and starts the new build, then takes the old copy's place`() {
        val home = tmp.newFolder("home")
        oldCopy(home)
        val r = run(agy.installScript()!!, home, archive = archive("echo \"\$GODEBUG \$AGY_CLI_DISABLE_AUTO_UPDATE \$*\""))
        assertEquals(0, r.code, r.output)
        assertTrue(r.output.trimEnd().endsWith(ExternalAgentSpec.DONE_MARK), r.output)
        // Through the launcher: Go's own resolver, no self-update, the arguments passed on.
        assertEquals("netdns=go true acp --login", agyOutput(home, "acp", "--login"))
        assertEquals(setOf("agy-android", "android-programs"), File(home, ".locus-agents").list()!!.toSet())
        assertEquals(setOf("agy", "antigravity"), File(home, ".locus-agents/agy-android").list()!!.toSet())
    }

    @Test
    fun `an install that fails at any point leaves the old copy working and nothing half-done`() {
        val good = archive("echo 1.6.4")
        val failures = mapOf(
            "removed by Google" to run404(),
            "offline" to { home: File -> run(agy.installScript()!!, home, curl = "echo 'curl: (6) Could not resolve host' >&2; exit 6") },
            "server error" to { home: File -> run(agy.installScript()!!, home, archive = good, status = 503) },
            "another file" to { home: File -> run(agy.installScript()!!, home, archive = good, sum = "0".repeat(128)) },
            "doesn't start" to { home: File -> run(agy.installScript()!!, home, archive = archive("echo 'no such library' >&2; exit 1")) },
            "x86" to { home: File -> run(agy.installScript()!!, home, archive = good, cpu = "x86_64") },
        )
        failures.forEach { (what, install) ->
            val home = tmp.newFolder()
            oldCopy(home)
            val r = install(home)
            assertNotEquals(0, r.code, what)
            assertEquals("old", agyOutput(home), what)
            assertEquals(listOf("agy"), File(home, ".locus-agents").list()!!.toList(), what)
        }
    }

    @Test
    fun `an install says when Google no longer has the build`() {
        val r = run404()(tmp.newFolder("home"))
        assertEquals(ExternalAgentSpec.GONE_EXIT, r.code)
        assertTrue("Google no longer has this version" in r.output, r.output)
    }

    @Test
    fun `where Android's linker isn't there the launcher says so`() {
        val home = tmp.newFolder("home")
        assertEquals(0, run(agy.installScript()!!, home, archive = archive("echo 1.6.4"), linker = false).code)
        val p = ProcessBuilder(File(home, "bin/agy").path).redirectErrorStream(true).apply { environment()["HOME"] = home.path }.start()
        assertTrue("can't start from here" in p.inputStream.bufferedReader().readText())
        assertEquals(126, p.waitFor())
    }

    @Test
    fun `the relink never deletes or downloads anything`() {
        val script = agy.phoneRestore!!
        assertFalse(Regex("""\brm\b""").containsMatchIn(script), script)
        assertFalse("curl" in script || "wget" in script, script)
        assertTrue("\"\$HOME/.locus-agents/agy/antigravity\"" in script && "/.locus-agents/agy-android/agy\"" in script && "ln -sf" in script && "/usr/local/bin/agy" in script, script)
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

    private class Ran(val code: Int, val output: String)

    /** The musl copy from before #780, linked as its install did. */
    private fun oldCopy(home: File) {
        val binary = File(home, ".locus-agents/agy/antigravity").apply { parentFile.mkdirs(); writeText("#!/bin/sh\necho old\n"); setExecutable(true) }
        val link = File(home, "bin/agy").apply { parentFile.mkdirs() }
        Files.createSymbolicLink(link.toPath(), binary.toPath())
    }

    /** What `agy` prints in [home]. */
    private fun agyOutput(home: File, vararg args: String): String =
        ProcessBuilder(listOf(File(home, "bin/agy").path) + args).apply { environment()["HOME"] = home.path }.start().inputStream.bufferedReader().readText().trim()

    /** A release archive as Google's: one program, `antigravity`, here a script that runs [body]. */
    private fun archive(body: String): File {
        val dir = tmp.newFolder()
        File(dir, "antigravity").apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }
        assertEquals(0, ProcessBuilder("tar", "-czf", "a.tgz", "antigravity").directory(dir).start().waitFor())
        return File(dir, "a.tgz")
    }

    private fun run404() = { home: File -> run(agy.installScript()!!, home, archive = archive("echo x"), status = 404) }

    /** Runs [script] in [home] on a stand-in Linux: `apk` does nothing, `curl` gives [archive], [linker] is whether Android's is bound. */
    private fun run(script: String, home: File, archive: File? = null, status: Int = 200, sum: String? = null, cpu: String = "aarch64", curl: String? = null, linker: Boolean = true): Ran {
        val tools = tmp.newFolder()
        fun tool(name: String, body: String) = File(tools, name).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }
        tool("apk", "exit 0")
        tool("uname", "echo $cpu")
        tool("curl", curl ?: "while [ \$# -gt 0 ]; do [ \"\$1\" = -o ] && cp '$archive' \"\$2\"; shift; done; printf $status")
        // macOS has no sha512sum everywhere; the check itself is the real one.
        tool("sha512sum", "read -r want file; have=\$(shasum -a 512 \"\$file\" 2>/dev/null || /usr/bin/sha512sum \"\$file\"); [ \"\$want\" = \"\${have%% *}\" ] || { echo FAILED; exit 1; }")
        val digest = sum ?: archive?.let { a -> java.security.MessageDigest.getInstance("SHA-512").digest(a.readBytes()).joinToString("") { "%02x".format(it) } }.orEmpty()
        val bin = File(home, "bin").apply { mkdirs() }
        val here = script.replace(Regex("[0-9a-f]{128}"), digest).replace("/usr/local/bin/agy", File(bin, "agy").path)
            .replace("/system/bin/linker64", if (linker) "/bin/sh" else "/no/linker64")
        val process = ProcessBuilder("sh", "-c", here).redirectErrorStream(true).apply {
            environment().clear()
            environment()["HOME"] = home.path
            environment()["PATH"] = "${tools.path}:${bin.path}:/usr/bin:/bin"
        }.start()
        return process.inputStream.bufferedReader().readText().let { Ran(process.waitFor(), it) }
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
