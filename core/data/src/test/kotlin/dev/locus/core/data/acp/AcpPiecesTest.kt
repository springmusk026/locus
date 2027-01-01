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
        assertTrue("da0908b0f4454f705f235981ea934a2f8ec29f5083b956a4999dac47e34ee471" in script)
        assertTrue("${ExternalAgentSpec.STEP_MARK}1" in script && "${ExternalAgentSpec.STEP_MARK}2" in script)
        assertTrue(script.trimEnd().endsWith(ExternalAgentSpec.DONE_MARK + "'"))
    }

    @Test
    fun `Antigravity installs on an ARM phone, and on x86 only runs a copy already there or over SSH`() {
        val arm = AgentCatalog.builtInFor(x86 = false).first { it.id == "antigravity-acp" }
        assertTrue(arm.installScript() != null && arm.runsOnPhone && !arm.phoneWithdrawn && arm.androidBuild)
        assertEquals("agy acp", arm.launchCommand(ExternalWhere.Phone("")))
        assertEquals("agy acp", arm.launchCommand(ExternalWhere.Ssh("h", "mac", "/src")))
        assertEquals("curl -fsSL https://antigravity.google/cli/install.sh | bash", arm.desktopInstall)
        // Google has no Android build for x86_64: no install, so ExternalAgents.install refuses it.
        val x86 = AgentCatalog.builtInFor(x86 = true)
        val agy = x86.first { it.id == "antigravity-acp" }
        assertTrue(agy.installScript() == null && agy.phoneWithdrawn && agy.runsOnPhone)
        // Only Antigravity differs; the other built-ins install on both, and none of them gets Android's files.
        assertEquals(listOf("antigravity-acp"), x86.filter { it.phoneWithdrawn }.map { it.id })
        assertEquals(AgentCatalog.builtInFor(x86 = false).filter { it.id != agy.id }, x86.filter { it.id != agy.id })
        assertEquals(listOf("antigravity-acp"), (x86 + AgentCatalog.legacy).filter { it.androidBuild }.map { it.id })
    }

    @Test
    fun `no built-in agent's script fetches Google's withdrawn musl builds`() {
        val scripts = (AgentCatalog.builtIn + AgentCatalog.legacy).flatMap { listOfNotNull(it.installScript(), it.phoneRestore) }
        assertTrue(scripts.isNotEmpty())
        for (script in scripts) {
            assertTrue("linux-arm-musl/cli_linux" !in script && "linux-x64-musl/cli_linux" !in script, script)
        }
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
    fun `Codex starts in the mode without its own sandbox on the phone, and as it is over SSH`() {
        val codex = AgentCatalog.builtIn.first { it.id == "codex-acp" }
        val launch = codex.launchCommand(ExternalWhere.Phone("app"))
        assertTrue(launch.startsWith("export CODEX_ACP_EXTERNAL_SANDBOX='true'; export INITIAL_AGENT_MODE='external-sandbox'; export CODEX_CONFIG='{"), launch)
        assertTrue(launch.endsWith("}'; codex-acp"), launch)
        assertEquals("codex-acp", codex.launchCommand(ExternalWhere.Ssh("h", "mac", "/src")))
        // The version Locus installs has the mode.
        assertTrue(!dev.locus.core.data.updates.Versions.isNewer(codex.phoneModes!!.since, AgentCatalog.CODEX_ACP.version))
    }

    @Test
    fun `Copilot runs its JavaScript package with Alpine's Node, not its single-file build`() {
        val script = AgentCatalog.builtIn.first { it.id == "github-copilot-cli" }.installScript()!!
        // The single executable unpacks the package on its first run; then `copilot` becomes the launcher script.
        assertTrue(script.indexOf("copilot --version") < script.indexOf("cat > /usr/local/bin/copilot"))
        assertTrue("exec /usr/bin/node \"\$f\" \"\$@\"" in script)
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
        assertEquals("https://registry.npmjs.org/@github/copilot/-/copilot-1.0.129.tgz", copilot.tarball)
        // sha512 of that tarball, checked against the downloaded file itself (2026-12-27).
        assertEquals(
            "513e7a1ecea5441ecd270ca4fb4e4b81a759b8603fafb88c70288be6989ccce4abe33e846a5530ae59f528e92b1b6379244a061c5a9b7343edefc9790569c08f",
            copilot.sha512,
        )
        assertTrue("echo \"${copilot.sha512}  " in AgentCatalog.builtIn.first { it.id == "github-copilot-cli" }.installScript()!!)
        assertEquals("https://registry.npmjs.org/@agentclientprotocol/codex-acp/-/codex-acp-2.18.0.tgz", AgentCatalog.CODEX_ACP.tarball)
        assertEquals("npm install -g @agentclientprotocol/codex-acp@2.18.0", AgentCatalog.builtIn.first { it.id == "codex-acp" }.desktopInstall)
        // The install sheet names the package and version, not the script.
        assertEquals("@github/copilot@1.0.129", AgentCatalog.builtIn.first { it.id == "github-copilot-cli" }.phoneInstall!!.first { it.kind == InstallStep.Kind.NPM }.subject)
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
    fun `each pinned download names one version for both CPUs, the version this update moved to`() {
        // Checked 2026-12-27 (Claude: 2027-01-01) against each vendor's own release page or manifest, and against the downloaded files themselves.
        val expected = mapOf(
            "claude-acp" to Triple(
                "v0.120.1",
                "da0908b0f4454f705f235981ea934a2f8ec29f5083b956a4999dac47e34ee471",
                "bb2ce33e26b67b184c92902890e86a72692a33ba30f1789d1078b81fb86b8c0e",
            ),
            "opencode" to Triple(
                "v2.6.7",
                "5395ecbc685f6ead39d783c8fbb9cbdd0fbbd09b6435283e1ca7cb15f96074cc",
                "18c3cc58bf2b81da9722d435e7af45609d194b3a504dc2cbf5806785176451a6",
            ),
            "kiro" to Triple(
                "/3.14.0/",
                "0888cb091d73c16e2a101c31190a9d81ac2ee9003c7e5a467c7de42ef54a8d9e",
                "73e3622c4f0b6b5c8271029b3b801acc6a7fab6c5934050ece83ee01bd41f624",
            ),
        )
        for ((id, pin) in expected) {
            val (version, arm64, x64) = pin
            val script = AgentCatalog.builtIn.first { it.id == id }.installScript()!!
            val urls = Regex("""https://[^']+""").findAll(script.lines().first { it.startsWith("case ") }).map { it.value }.toList()
            assertEquals(2, urls.size, id)
            assertTrue(urls.all { version in it }, "$id: $urls")
            assertTrue(urls.any { "arm64" in it || "aarch64" in it } && urls.any { "x64" in it || "x86_64" in it }, id)
            // Each CPU's address goes with its own checksum.
            val sums = Regex("[0-9a-f]{64}").findAll(script).map { it.value }.toSet()
            assertEquals(setOf(arm64, x64), sums, id)
            val (arm, intel) = script.lines().first { it.startsWith("case ") }.split(";;").let { it[0] to it[1] }
            assertTrue(arm64 in arm && ("arm64" in arm || "aarch64" in arm) && x64 in intel, "$id: $arm / $intel")
        }
        assertEquals("2.18.0", AgentCatalog.CODEX_ACP.version)
        assertEquals("1.0.129", AgentCatalog.COPILOT.version)
        assertEquals("0.74.0", AgentCatalog.GEMINI_CLI.version)
        // Codex stays off 2.14.x, which didn't start on a Node without zstd.
        assertTrue(!AgentCatalog.CODEX_ACP.version.startsWith("2.14."))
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
        assertEquals("exec \"\${SHELL:-/bin/sh}\" -lc 'cd -- '\\''/home/me/it'\\''\\'\\'''\\''s here'\\'' && export PATH=\"\$PATH:\$HOME/.local/bin:\$HOME/.opencode/bin\" && gemini --acp'", line)
    }
}
