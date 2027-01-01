package dev.locus.core.data.remote

import dev.locus.core.agent.ChatPolicy
import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.FileOrigin
import dev.locus.core.agent.RunScope
import dev.locus.core.agent.SavedOutput
import dev.locus.core.agent.Taint
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.tools.ChangeOwner
import dev.locus.core.agent.tools.FileOrigins
import dev.locus.core.data.agent.ReviewerBlock
import dev.locus.core.data.agent.ReviewerOverrides
import dev.locus.core.data.repository.RewindFile
import dev.locus.core.datastore.SecretStore
import dev.locus.core.llm.LlmJson
import dev.locus.core.model.ChatMode
import dev.locus.core.model.ChatScopeSpec
import dev.locus.core.model.DiscoveryTools
import dev.locus.core.model.MemoryScope
import dev.locus.core.model.Part
import dev.locus.core.model.Project
import dev.locus.core.model.SshAuth
import dev.locus.core.model.SshHost
import dev.locus.core.model.Verification
import dev.locus.core.remote.SftpFs
import dev.locus.core.remote.SshService
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Remote execution end to end (docs/design/remote-execution.md): the real data layer, the real tools
 * and SshService, against an in-process SSH and SFTP server ([TestSshServer]) whose commands run on
 * this machine. Real time, not virtual: the server and the jobs run on real threads.
 */
class RemoteExecutionTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val graph = TestGraph(scope)
    private val dir = Files.createTempDirectory("remote-exec").toFile()
    private val sshHome = File(dir, "home/${TestSshServer.USER}").apply { mkdirs() }
    private val keyDir = File(dir, "keys").apply { mkdirs() }
    private val servers = mutableListOf<TestSshServer>()
    private lateinit var project: Project
    private lateinit var chatId: String

    private val remoteFolder get() = File(sshHome, "locus/app")

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.close() } }
        // Jobs left running (a service) end with the test.
        runCatching { ProcessBuilder("pkill", "-f", sshHome.path).start().waitFor() }
        scope.cancel()
        // Never deleteRecursively: it would follow the link a test plants on the machine.
        dev.locus.core.model.FileTrees.delete(dir)
    }

    private fun server(keyless: Boolean = false, publicKey: java.security.PublicKey? = null, port: Int = 0) =
        TestSshServer(sshHome, keyDir, keyless, publicKey, port).also { servers += it }

    /** A project with a few files, and the machine saved in Settings with its host key confirmed. */
    private suspend fun setUp(server: TestSshServer, auth: SshAuth = SshAuth.PASSWORD, privateKey: String? = null) {
        graph.remote.pollMs = 50
        graph.remote.settleMs = 1_000
        graph.remote.reconnectMs = 500
        project = graph.projects.create("App", "projects/app")!!
        chatId = graph.conversations.create(null, project.id).id
        val local = local()
        File(local, "src").mkdirs()
        File(local, "src/main.py").writeText("print('hi')\n")
        File(local, "a.txt").writeText("first\n")
        File(local, "gone.txt").writeText("to be deleted on the machine\n")
        File(local, "gradlew").apply { writeText("#!/bin/sh\necho wrapper\n"); setExecutable(true) }
        // Never copied: secrets by name, a file holding a vault value, folders that stay.
        File(local, ".env").writeText("TOKEN=abc\n")
        File(local, "id_rsa").writeText("-----BEGIN OPENSSH PRIVATE KEY-----\n")
        graph.secrets.put(SecretStore.providerKey("anthropic"), "sk-ant-test-0123456789abcdef")
        File(local, "config.js").writeText("const key = 'sk-ant-test-0123456789abcdef'\n")
        File(local, "node_modules/x").mkdirs()
        File(local, "node_modules/x/index.js").writeText("module.exports = 1\n")
        File(local, ".git").mkdirs()
        File(local, ".git/HEAD").writeText("ref: refs/heads/main\n")
        val fingerprint = graph.ssh.probeFingerprint("127.0.0.1", server.port)
        graph.settingsRepository.saveSshHost(
            SshHost("h1", "build", "127.0.0.1", server.port, TestSshServer.USER, auth.id, fingerprint),
            password = if (auth == SshAuth.PASSWORD) TestSshServer.PASSWORD else null, privateKey = privateKey, passphrase = null,
        )
    }

    private fun local() = File(graph.workspace.base, "projects/app")

    private suspend fun link() {
        val preview = graph.remote.preview(project.folder, "h1", "~/locus/app")
        graph.remote.link(project.id, project.folder, "h1", preview.folder)
    }

    private val chatScope get() = ChatScopeSpec(project.id, project.folder, MemoryScope.PROJECT_AND_GLOBAL)

    private fun context(call: String = "call-1") = ToolCallContext(
        conversationId = chatId, callId = call, depth = 0, reviewer = null,
        changeOwner = ChangeOwner(chatId, "turn-1"), run = RunScope(project = chatScope),
    )

    private fun tool(name: String): Tool = graph.tools.registry[name]!!

    private suspend fun call(name: String, vararg args: Pair<String, Any>): ToolResult = withContext(ChatScope.element(chatScope) + context()) {
        tool(name).execute(JsonObject(args.associate { (k, v) -> k to (if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString())) }))
    }

    @Test
    fun `the preview lists what will be copied, and secrets and heavy folders never leave`() = runBlocking<Unit> {
        setUp(server())
        val preview = graph.remote.preview(project.folder, "h1", "~/locus/app")
        assertEquals(remoteFolder.path, preview.folder)
        assertFalse(preview.folderExists)
        assertEquals(setOf("a.txt", "gone.txt", "gradlew", "src/main.py"), preview.upload.toSet())
        assertTrue(listOf(".env", "id_rsa", "config.js").all { it in preview.secrets }, preview.secrets.toString())
        assertTrue("node_modules" in preview.stays && ".git" in preview.stays, preview.stays.toString())
        assertFalse(remoteFolder.exists(), "a preview copies nothing")

        graph.remote.link(project.id, project.folder, "h1", preview.folder)
        assertEquals("print('hi')\n", File(remoteFolder, "src/main.py").readText())
        assertTrue(File(remoteFolder, "gradlew").canExecute(), "the executable bit is kept")
        listOf(".env", "id_rsa", "config.js", "node_modules", ".git").forEach { assertFalse(File(remoteFolder, it).exists(), "$it must not be copied") }
        assertEquals("h1", graph.settingsRepository.current().projectRemotes[project.id]?.hostId)
    }

    @Test
    fun `run_command runs on the machine in the synced folder and brings changes back`() = runBlocking<Unit> {
        setUp(server())
        link()
        // An edit on the phone reaches the machine before the command runs.
        File(local(), "a.txt").writeText("edited on the phone\n")
        val result = call(
            "run_command",
            "command" to "pwd && cat a.txt && echo made > made.txt && echo more >> a.txt && rm gone.txt && cat .env 2>&1 || true",
        )
        assertFalse(result.isError, result.content)
        assertTrue(result.content.startsWith("Exit code 0 ("), result.content)
        assertTrue("[Ran on build in ${remoteFolder.path}" in result.content, result.content)
        assertTrue(remoteFolder.canonicalPath in result.content || remoteFolder.path in result.content)
        assertTrue("edited on the phone" in result.content)
        assertFalse("TOKEN=abc" in result.content, "the .env file is not on the machine")

        // The command's changes came back, each tracked on the turn's changes card.
        assertEquals("made\n", File(local(), "made.txt").readText())
        assertEquals("edited on the phone\nmore\n", File(local(), "a.txt").readText())
        assertFalse(File(local(), "gone.txt").exists())
        val tracked = graph.changes.observe(chatId).first().associateBy { it.path }
        assertEquals(setOf("projects/app/made.txt", "projects/app/a.txt", "projects/app/gone.txt"), tracked.keys)

        // The verification card reads the result like a local one, and says where it ran.
        val outcome = Verification.parse(Verification.Command(Verification.Kind.TEST, "make"), result.content, result.isError)
        assertEquals(true, outcome.passed)
        assertEquals("build", outcome.host)
        assertNotNull(outcome.durationMs)
    }

    @Test
    fun `a long command keeps running on the machine and the same call picks up its result`() = runBlocking<Unit> {
        setUp(server())
        link()
        val release = File(dir, "release")
        val command = "while [ ! -f '${release.path}' ]; do sleep 0.05; done; echo built > out.bin.txt; echo finished"
        val first = call("run_command", "command" to command, "timeout_seconds" to 1)
        assertTrue(first.content.startsWith("Still running on build"), first.content)
        assertFalse(File(local(), "out.bin.txt").exists())

        // As after the phone slept: the same command attaches to the running job instead of starting it again.
        val picked = scope.async { call("run_command", "command" to command, "timeout_seconds" to 60) }
        withTimeout(30_000) { graph.remote.activity.first { it[project.id] == RemoteActivity.RUNNING } }
        release.createNewFile()
        val second = picked.await()
        assertTrue(second.content.startsWith("Exit code 0"), second.content)
        assertTrue("Started by an earlier call" in second.content)
        assertTrue("finished" in second.content)
        assertEquals("built\n", File(local(), "out.bin.txt").readText())

        // Reported once: running it again starts it afresh.
        val third = call("run_command", "command" to "echo again", "timeout_seconds" to 30)
        assertFalse("Started by an earlier call" in third.content)
    }

    @Test
    fun `a dropped connection is reconnected and the job followed to its end`() = runBlocking<Unit> {
        val first = server()
        setUp(first)
        link()
        // The job ends only when the test says so, not after a sleep raced against the steps below.
        val release = File(dir, "release")
        val run = scope.async {
            call("run_command", "command" to "while [ ! -f '${release.path}' ]; do sleep 0.05; done; echo survived", "timeout_seconds" to 60)
        }
        // Started on the machine and being followed there.
        withTimeout(30_000) { graph.remote.activity.first { it[project.id] == RemoteActivity.RUNNING } }
        // The machine's SSH server goes away mid-wait (as a network change would cut it) and comes back.
        first.close()
        server(port = first.port)
        // Only now can the job end, so its result can only be reached over a new connection.
        release.createNewFile()
        val result = run.await()
        assertTrue(result.content.startsWith("Exit code 0"), result.content)
        assertTrue("survived" in result.content)
    }

    @Test
    fun `the saved output of a command the user ran anyway is remembered as a run's is`() = runBlocking<Unit> {
        setUp(server())
        link()
        val overrides = ReviewerOverrides(graph.conversations, graph.settingsRepository, graph.tools, graph.projects) { _, _ -> }
        graph.workspace.origins.mark("projects/app/a.txt", FileOrigin.of(FileOrigin.Kind.CONNECTOR, "docs"))
        val saved = File(local(), SavedOutput.DIR)
        /** The origin of the file the whole output of [command] was saved to. */
        suspend fun origin(command: String, midTask: Boolean): FileOrigin? {
            val before = saved.list().orEmpty().toSet()
            val block = ReviewerBlock("b", "run_command", command, JsonObject(mapOf("command" to JsonPrimitive(command))).toString(), "not part of the task")
            assertNotNull(if (midTask) withContext(ChatScope.element(chatScope) + context()) { overrides.run(chatId, block, true) } else overrides.run(chatId, block, false))
            val file = saved.listFiles().orEmpty().single { it.name !in before && it.extension == "log" }
            return graph.workspace.origins.of(graph.workspace.originKey(file))
        }
        val lines = "awk 'BEGIN { for (i = 0; i < 30000; i++) print i }'"
        for (midTask in listOf(false, true)) {
            assertEquals(FileOrigin.Kind.OWN_OUTPUT, origin(lines, midTask)?.kind, "$midTask")
            assertEquals("a file written after reading a file sent by the connector docs", origin("cat a.txt; $lines", midTask)?.label, "$midTask")
            assertEquals(FileOrigin.Kind.RESULT, origin("curl -s -m 1 https://example.invalid/; $lines", midTask)?.kind, "$midTask")
        }
    }

    @Test
    fun `services run on the machine and their logs are read there`() = runBlocking<Unit> {
        setUp(server())
        link()
        val started = call("linux_service_start", "name" to "web", "command" to "echo listening on 8000; sleep 30")
        assertFalse(started.isError, started.content)
        assertTrue("running on build" in started.content)
        assertTrue("listening on 8000" in call("linux_service_log", "name" to "web").content)
        assertTrue("web (running)" in call("linux_service_list").content)
        assertTrue("Stopped" in call("linux_service_stop", "name" to "web").content)
    }

    @Test
    fun `in a tool-discovery chat, call_tool and deferred tools still run on the machine`() = runBlocking<Unit> {
        setUp(server())
        link()
        val chat = graph.conversations.get(chatId)
        assertEquals(DiscoveryTools.CURRENT, chat?.toolDiscovery)
        val tools = graph.tools.forChat(chat)
        assertFalse("linux_service_list" in tools.specs.map { it.name }, "linux_service_list is deferred in a discovery chat")

        /** What the agent loop does first: a call_tool (or a deferred tool called by name) becomes the real call. */
        suspend fun run(name: String, args: String): ToolResult {
            val resolved = tools.resolve(Part.ToolCall("c-$name", name, args))
            assertNull(resolved.error, resolved.error)
            val tool = tools[resolved.call.name]!!
            val parsed = LlmJson.parseToJsonElement(resolved.call.argumentsJson) as JsonObject
            return withContext(ChatScope.element(chatScope) + context()) { tool.execute(parsed) }
        }

        // Through call_tool, run_command is the same remote-routed tool.
        val viaCallTool = run(DiscoveryTools.CALL_TOOL, """{"name":"run_command","arguments":{"command":"pwd"}}""")
        assertTrue("[Ran on build in ${remoteFolder.path}" in viaCallTool.content, viaCallTool.content)
        // A deferred tool through call_tool, and by its own name (provider-native search), runs there too.
        run(DiscoveryTools.CALL_TOOL, """{"name":"linux_service_start","arguments":{"name":"web","command":"echo up; sleep 30"}}""")
        assertTrue("web (running)" in run(DiscoveryTools.CALL_TOOL, """{"name":"linux_service_list","arguments":{}}""").content)
        assertTrue("Stopped" in run("linux_service_stop", """{"name":"web"}""").content)

        // Taint still sees where it runs: the resolved call asks first in a tainted run.
        val resolved = tools.resolve(Part.ToolCall("c-t", DiscoveryTools.CALL_TOOL, """{"name":"run_command","arguments":{"command":"make"}}"""))
        val reason = withContext(ChatScope.element(chatScope)) {
            Taint.reason(tools[resolved.call.name]!!, LlmJson.parseToJsonElement(resolved.call.argumentsJson) as JsonObject, setOf("web_read"), emptySet())
        }
        assertTrue(reason != null && "runs on build" in reason, reason)
    }

    @Test
    fun `in a tainted run a remote command asks first, and Workspace mode refuses it`() = runBlocking<Unit> {
        setUp(server())
        val runCommand = tool("run_command")
        val args = JsonObject(mapOf("command" to JsonPrimitive("make")))
        // Before linking it stays on the phone: run_command is a local tool, which taint doesn't hold back.
        withContext(ChatScope.element(chatScope)) { assertNull(Taint.reason(runCommand, args, setOf("web_read"), emptySet())) }
        link()
        withContext(ChatScope.element(chatScope)) {
            val reason = Taint.reason(runCommand, args, setOf("web_read"), emptySet())
            assertTrue(reason != null && "runs on build" in reason, reason)
            assertNull(Taint.reason(runCommand, args, emptySet(), emptySet()), "an untainted run goes by the usual policy")
            assertNotNull(ChatPolicy.modeDenial(ChatMode.WORKSPACE, runCommand, args))
            assertNull(ChatPolicy.modeDenial(ChatMode.FULL, runCommand, args))
        }
        // Outside the project nothing is routed.
        assertNull(Taint.reason(runCommand, args, setOf("web_read"), emptySet()))
    }

    @Test
    fun `sftp tools copy large files and whole folders both ways, intact, over one call each`() = runBlocking<Unit> {
        setUp(server())
        val big = kotlin.random.Random(7).nextBytes(5 * 1024 * 1024 + 123)
        File(local(), "data/big.bin").apply { parentFile.mkdirs(); writeBytes(big) }
        File(local(), "data/nested/deep/n.txt").apply { parentFile.mkdirs(); writeText("nested\n") }
        repeat(30) { File(local(), "data/many/f$it.txt").apply { parentFile.mkdirs(); writeText("file $it\n") } }
        val out = File(sshHome, "up/data")

        val up = call("sftp_upload", "host" to "build", "workspace_path" to "data", "remote_path" to out.path)
        assertTrue("Uploaded 32 files" in up.content, up.content)
        kotlin.test.assertContentEquals(big, File(out, "big.bin").readBytes())
        assertEquals("nested\n", File(out, "nested/deep/n.txt").readText())
        assertTrue(out.walk().none { it.name.startsWith(SftpFs.PART_PREFIX) || it.name.startsWith(SftpFs.OLD_PREFIX) })

        // One file replacing an executable keeps it executable; a missing folder on the way is made.
        val script = File(sshHome, "bin/run.sh").apply { parentFile.mkdirs(); writeText("old"); setExecutable(true) }
        File(local(), "run.sh").writeText("#!/bin/sh\necho new\n")
        call("sftp_upload", "host" to "build", "workspace_path" to "run.sh", "remote_path" to script.path)
        assertEquals("#!/bin/sh\necho new\n", script.readText())
        assertTrue(script.canExecute())
        call("sftp_upload", "host" to "build", "workspace_path" to "run.sh", "remote_path" to File(sshHome, "fresh/dir/run.sh").path)
        assertTrue(File(sshHome, "fresh/dir/run.sh").isFile)

        // A link on the machine isn't followed into the phone.
        // The target stands for a folder outside what was asked for; a real system folder isn't needed.
        val outside = File(dir, "outside").apply { mkdirs(); File(this, "passwd").writeText("secret") }
        Files.createSymbolicLink(File(out, "etc").toPath(), outside.toPath())
        val down = call("sftp_download", "host" to "build", "remote_path" to out.path, "workspace_path" to "back")
        assertTrue("Downloaded 32 files" in down.content, down.content)
        kotlin.test.assertContentEquals(big, File(local(), "back/big.bin").readBytes())
        assertEquals("file 29\n", File(local(), "back/many/f29.txt").readText())
        assertEquals("nested\n", File(local(), "back/nested/deep/n.txt").readText())
        assertFalse(File(local(), "back/etc").exists())

        call("sftp_download", "host" to "build", "remote_path" to "${out.path}/big.bin", "workspace_path" to "one.bin")
        kotlin.test.assertContentEquals(big, File(local(), "one.bin").readBytes())
        assertEquals("a file copied from the machine build", graph.workspace.origins.of("projects/app/one.bin")?.label)
        // Every new file of a folder is known before the first is written, in one save; one it replaces keeps its own version unmarked.
        val origins = graph.workspace.origins
        assertEquals("a file copied from the machine build", origins.of("projects/app/back/many/f29.txt")?.label)
        File(local(), "blocked").mkdirs()
        File(local(), "blocked/many").writeText("mine")
        assertTrue(runCatching { call("sftp_download", "host" to "build", "remote_path" to out.path, "workspace_path" to "blocked") }.isFailure)
        (0..29).forEach { assertNotNull(origins.of("projects/app/blocked/many/f$it.txt"), "$it") }
        assertNull(origins.of("projects/app/blocked/many"))
        File(local(), "mine/nested/deep").mkdirs()
        File(local(), "mine/nested/deep/n.txt").writeText("mine")
        call("sftp_download", "host" to "build", "remote_path" to out.path, "workspace_path" to "mine")
        assertNotNull(origins.of("projects/app/mine/nested/deep/n.txt"))
        assertNull(origins.of(FileOrigins.kept(graph.workspace.trashEntries().single { it.originalPath.endsWith("mine/nested/deep/n.txt") }.id)))
        val missing = assertFailsWith<ToolException> { call("sftp_download", "host" to "build", "remote_path" to "${out.path}/nope", "workspace_path" to "x") }
        assertTrue("doesn't exist" in missing.message.orEmpty(), missing.message)
    }

    @Test
    fun `keyless machines work`() = runBlocking<Unit> {
        setUp(server(keyless = true), auth = SshAuth.NONE)
        link()
        val result = call("run_command", "command" to "echo keyless")
        assertTrue(result.content.startsWith("Exit code 0") && "keyless" in result.content, result.content)
    }

    @Test
    fun `key logins work`() = runBlocking<Unit> {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pem = ByteArrayOutputStream().also { OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(pair, "test", null, it) }.toString(Charsets.UTF_8)
        setUp(server(publicKey = pair.public), auth = SshAuth.KEY, privateKey = pem)
        link()
        val result = call("run_command", "command" to "echo with-key")
        assertTrue(result.content.startsWith("Exit code 0") && "with-key" in result.content, result.content)
    }

    @Test
    fun `a machine presenting another host key is refused`() = runBlocking<Unit> {
        setUp(server())
        link()
        val host = graph.settingsRepository.current().sshHosts.single()
        graph.settingsRepository.saveSshHost(host.copy(fingerprint = "SHA256:not-the-real-key"), null, null, null)
        val e = assertFailsWith<ToolException> { call("run_command", "command" to "echo hi") }
        assertTrue(e.message.orEmpty().startsWith("SECURITY"), e.message)
    }

    @Test
    fun `a missing folder holding shell syntax is reported as text and never run on the machine`() = runBlocking<Unit> {
        setUp(server())
        link()
        val marker = File(dir, "pwned")
        listOf(
            "/no/such/\$(touch ${marker.path})",
            "/no/such/`touch ${marker.path}`",
            "/no/such/a\"; touch ${marker.path}; echo \"",
            "/no/such/it's'; touch ${marker.path}; echo '",
        ).forEach { cwd ->
            val result = call("run_command", "command" to "echo should-not-run", "cwd" to cwd)
            assertTrue("Locus: the folder $cwd doesn't exist on build." in result.content, result.content)
            assertTrue(result.content.startsWith("Exit code 97"), result.content)
            assertFalse("should-not-run" in result.content.substringAfter("doesn't exist"), result.content)
            assertFalse(marker.exists(), "the folder name ran on the machine: $cwd")
        }
        // A folder with a line break is refused before anything runs there.
        val e = assertFailsWith<ToolException> {
            call("run_command", "command" to "echo should-not-run", "cwd" to "/no/such\ntouch ${marker.path}")
        }
        assertTrue("control characters" in e.message.orEmpty(), e.message)
        assertFalse(marker.exists())
    }

    @Test
    fun `the script changes folder after -- so a folder starting with a dash isn't read as an option (#698)`() {
        val script = RemoteExecution.script(folder = "-rf", alias = "build", cwd = "/workspace", command = "ls")
        assertTrue("\ncd -- '-rf' || " in script, script)
        val home = RemoteExecution.script(folder = "~/-x", alias = "build", cwd = "/workspace", command = "ls")
        assertTrue("\ncd -- \"\$HOME\"" in home, home)
    }

    @Test
    fun `a file the command replaced with a folder comes back whole on a rewind`() = runBlocking<Unit> {
        setUp(server())
        link()
        val result = call("run_command", "command" to "rm gone.txt && mkdir gone.txt && echo y > gone.txt/x")
        assertFalse(result.isError, result.content)
        assertTrue(File(local(), "gone.txt/x").isFile)
        val plan = graph.changes.rewindPlan(chatId, listOf("turn-1"))
        assertTrue(plan.all { it.state == RewindFile.State.RESTORE }, plan.toString())
        graph.changes.rewind(chatId, listOf("turn-1"))
        assertEquals("to be deleted on the machine\n", File(local(), "gone.txt").readText())
    }
}
