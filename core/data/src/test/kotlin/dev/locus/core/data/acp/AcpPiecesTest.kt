package dev.locus.core.data.acp

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The small parts: line framing, the install scripts and the SSH command line. */
class AcpPiecesTest {
    @Test
    fun `lines are split on newline, CRLF is trimmed, an overlong line is dropped`() {
        val lines = mutableListOf<String>()
        val a = LineAssembler(maxBytes = 8)
        a.feed("ab\r\ncd".toByteArray()) { lines += it }
        a.feed("e\n0123456789\nok\nlast".toByteArray()) { lines += it }
        a.finish { lines += it }
        assertEquals(listOf("ab", "cde", "ok", "last"), lines)
        assertEquals(1, a.dropped)
    }

    @Test
    fun `a multibyte character split across reads stays whole`() {
        val bytes = "é\n".toByteArray()
        val lines = mutableListOf<String>()
        val a = LineAssembler()
        a.feed(bytes, 0, 1) { lines += it }
        a.feed(bytes, 1, bytes.size - 1) { lines += it }
        assertEquals(listOf("é"), lines)
    }

    @Test
    fun `download installs check the registry's checksum and tick off steps`() {
        val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
        val script = claude.installScript()!!
        assertTrue(script.startsWith("set -e"))
        assertTrue("sha256sum -c -" in script)
        assertTrue("31d28fd9803e76c930b81cd6ee5d952e16041489d45a2c1c583b9deab6a00784" in script)
        assertTrue("${ExternalAgentSpec.STEP_MARK}1" in script && "${ExternalAgentSpec.STEP_MARK}2" in script)
        assertTrue(script.trimEnd().endsWith(ExternalAgentSpec.DONE_MARK + "'"))
    }

    @Test
    fun `Antigravity installs Google's musl build, checked against its SHA-512`() {
        val script = AgentCatalog.builtIn.first { it.id == "antigravity-acp" }.installScript()!!
        assertTrue("cli_linux_arm64_musl.tar.gz" in script && "cli_linux_x64_musl.tar.gz" in script)
        assertTrue("sha512sum -c -" in script)
        assertTrue("8e4fed4ceacc980cdaeafbaa94783073e5a6ce6e7e82dde276c03b35f5c7c7b853b19b88d9ec733c216c0f55968377fbb5becbb10a8f6bbad1d5c48e77e373a1" in script)
        assertTrue("/usr/local/bin/agy" in script)
    }

    @Test
    fun `Gemini CLI is no longer offered, but its chats still find it`() {
        assertTrue(AgentCatalog.builtIn.none { it.id == "gemini" })
        assertEquals("gemini --acp", AgentCatalog.find("gemini", emptyList())?.command)
    }

    @Test
    fun `Kiro runs on Alpine's Node on the phone, and its install adds it and quiets the root warning`() {
        val kiro = AgentCatalog.builtIn.first { it.id == "kiro" }
        assertEquals("export KIRO_KAS_NODE_PATH='/usr/bin/node'; kiro-cli acp", kiro.launchCommand(ExternalWhere.Phone("app")))
        assertEquals("kiro-cli acp", kiro.launchCommand(ExternalWhere.Ssh("h", "mac", "/src")))
        val script = kiro.installScript()!!
        assertTrue("nodejs" in kiro.phoneInstall!!.first().command)
        assertTrue("kiro-cli settings app.warnOnElevatedPrivileges false" in script)
        assertTrue(script.indexOf("KIRO_KAS_NODE_PATH") < script.indexOf("${ExternalAgentSpec.STEP_MARK}1"))
        assertEquals("claude-agent-acp", AgentCatalog.builtIn.first { it.id == "claude-acp" }.launchCommand(ExternalWhere.Phone("app")))
    }

    @Test
    fun `Copilot runs its JavaScript package with Alpine's Node, not its single-file build`() {
        val script = AgentCatalog.builtIn.first { it.id == "github-copilot-cli" }.installScript()!!
        // The single executable unpacks the package on its first run; then `copilot` becomes the launcher script.
        assertTrue(script.indexOf("copilot --version") < script.indexOf("cat > /usr/local/bin/copilot"))
        assertTrue("exec /usr/bin/node \"\${d}index.js\" \"\$@\"" in script)
        // npm's own `copilot` link goes first, then the pinned package goes in (it was `npm install -g @github/copilot`).
        assertTrue(script.indexOf("rm -f /usr/local/bin/copilot") < script.indexOf("npm install -g"))
        assertTrue("/usr/local/lib/node_modules/@github/copilot/npm-loader.js" in script)
    }

    @Test
    fun `npm agents install one pinned version, checked against its SHA-512 first`() {
        val npmAgents = (AgentCatalog.builtIn + AgentCatalog.legacy).filter { spec -> spec.phoneInstall.orEmpty().any { it.kind == InstallStep.Kind.NPM } }
        assertEquals(setOf("codex-acp", "github-copilot-cli", "gemini"), npmAgents.map { it.id }.toSet())
        for (spec in npmAgents) {
            val script = spec.installScript()!!
            val install = script.lines().filter { "npm install" in it }
            // One install, of a downloaded tarball, never a registry name that floats to whatever is newest.
            assertEquals(1, install.size, spec.id)
            assertTrue(install.single().startsWith("npm install -g --ignore-scripts ") && install.single().trimEnd().endsWith(".tgz\""), install.single())
            val check = script.indexOf("| sha512sum -c -")
            assertTrue(check in 0 until script.indexOf(install.single()), spec.id)
            assertTrue(script.indexOf("curl -fsSL -o") in 0 until check, spec.id)
            // Node, npm and curl come first.
            assertTrue("nodejs npm curl" in spec.phoneInstall!!.first().command, spec.id)
        }
        val copilot = AgentCatalog.COPILOT
        assertEquals("https://registry.npmjs.org/@github/copilot/-/copilot-1.0.122.tgz", copilot.tarball)
        // sha512 of that tarball, computed from the file itself (2026-12-08).
        assertEquals(
            "16129753622144da449bd1d6cd6f05983d9aa2c395d335512b70edd379cdd23e8aaa877d59e87a2b3ef71cf7fa8ce854f8d0f4947e031c7bacb1e48522ea67aa",
            copilot.sha512,
        )
        assertTrue("echo \"${copilot.sha512}  " in AgentCatalog.builtIn.first { it.id == "github-copilot-cli" }.installScript()!!)
        assertEquals("https://registry.npmjs.org/@agentclientprotocol/codex-acp/-/codex-acp-2.13.0.tgz", AgentCatalog.CODEX_ACP.tarball)
        assertEquals("npm install -g @agentclientprotocol/codex-acp@2.13.0", AgentCatalog.builtIn.first { it.id == "codex-acp" }.desktopInstall)
        // The install sheet names the package and version, not the script.
        assertEquals("@github/copilot@1.0.122", AgentCatalog.builtIn.first { it.id == "github-copilot-cli" }.phoneInstall!!.first { it.kind == InstallStep.Kind.NPM }.subject)
        assertFailsWith<IllegalArgumentException> { AgentCatalog.NpmPackage("x", "1.0.0", "sha1-abc").sha512 }
    }

    @Test
    fun `Codex signs in with the binary codex-acp bundles, else codex, else codex-acp cli`() {
        val root = kotlin.io.path.createTempDirectory("codex").toFile()
        try {
            fun resolve(): String {
                val p = ProcessBuilder("sh", "-c", AgentCatalog.CODEX + "\nprintf '%s' \"\$*\"")
                    .apply { environment()["PATH"] = "${root.path}/bin:/usr/bin:/bin" }
                    .start()
                return p.inputStream.bufferedReader().readText().also { p.waitFor() }
            }
            val pkg = java.io.File(root, "lib/node_modules/@agentclientprotocol/codex-acp")
            java.io.File(pkg, "dist").mkdirs()
            java.io.File(pkg, "dist/index.js").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
            java.io.File(root, "bin").mkdirs()
            java.nio.file.Files.createSymbolicLink(java.io.File(root, "bin/codex-acp").toPath(), java.io.File(pkg, "dist/index.js").toPath())
            assertEquals("codex-acp cli", resolve())
            java.io.File(root, "bin/codex").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
            assertEquals("codex", resolve())
            // The layout on the phone: @openai/codex-linux-arm64/vendor/aarch64-unknown-linux-musl/bin/codex inside codex-acp.
            val bundled = java.io.File(pkg, "node_modules/@openai/codex-linux-arm64/vendor/aarch64-unknown-linux-musl/bin/codex")
            bundled.parentFile.mkdirs()
            bundled.apply { writeText("#!/bin/sh\n"); setExecutable(true) }
            assertEquals(bundled.canonicalPath, java.io.File(resolve()).canonicalPath)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `an install's output keeps the last state of a rewritten line, without colours`() {
        val log = InstallLog(maxLines = 3) { !it.startsWith("@@") }
        log.feed(0, "\u001B[32mfetch\u001B[0m https://dl-cdn.alpinelinux.org\r\n")
        log.feed(0, "(1/2) Installing ripgrep\n@@locus-step 2\n")
        log.feed(1, "  10%\r  55%")
        assertEquals("fetch https://dl-cdn.alpinelinux.org\n(1/2) Installing ripgrep\n  55%", log.text())
        log.feed(1, "\r 100%\n")
        log.feed(0, "pkg: OK")
        log.close()
        // Only the last three lines are kept; the newest is last.
        assertEquals("(1/2) Installing ripgrep\n 100%\npkg: OK", log.text())
    }

    @Test
    fun `every built-in agent has a source and a command`() {
        AgentCatalog.builtIn.forEach {
            assertTrue(it.source.startsWith("https://"), it.id)
            assertTrue(it.command.isNotBlank() && it.binary.isNotBlank(), it.id)
        }
    }

    @Test
    fun `the SSH command quotes the folder and runs through the login shell`() {
        val line = AgentLauncher.remoteCommand("gemini --acp", "/home/me/it's here")
        assertEquals("exec \"\${SHELL:-/bin/sh}\" -lc 'cd -- '\\''/home/me/it'\\''\\'\\'''\\''s here'\\'' && gemini --acp'", line)
    }
}
