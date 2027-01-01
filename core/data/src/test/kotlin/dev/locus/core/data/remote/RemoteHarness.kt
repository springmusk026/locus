package dev.locus.core.data.remote

import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.RunScope
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.tools.ChangeOwner
import dev.locus.core.datastore.VaultAccess
import dev.locus.core.model.ChatScopeSpec
import dev.locus.core.model.MemoryScope
import dev.locus.core.model.Project
import dev.locus.core.model.SshAuth
import dev.locus.core.model.SshHost
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files

/**
 * The set-up of [RemoteExecutionTest] for the sync tests: the real data layer and tools against [TestSshServer], a
 * project `projects/app` with a.txt and src/main.py, and the machine "build". Uses only API that existed before #808.
 */
class RemoteHarness(vault: VaultAccess = VaultAccess.AlwaysOpen, /** Runs as the machine takes a login. */ onLogin: () -> Unit = {}) : AutoCloseable {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val graph = TestGraph(scope, vault = vault)
    val dir: File = Files.createTempDirectory("remote-sync-e2e").toFile()
    val sshHome = File(dir, "home/${TestSshServer.USER}").apply { mkdirs() }
    private val keyDir = File(dir, "keys").apply { mkdirs() }
    private val server = TestSshServer(sshHome, keyDir, onLogin = onLogin)
    lateinit var project: Project
    private lateinit var chatId: String

    val remoteFolder get() = File(sshHome, "locus/app")

    fun local() = File(graph.workspace.base, "projects/app")

    fun phone(path: String) = File(local(), path)

    fun machine(path: String) = File(remoteFolder, path)

    suspend fun setUp() {
        graph.remote.pollMs = 50
        graph.remote.settleMs = 1_000
        project = graph.projects.create("App", "projects/app")!!
        chatId = graph.conversations.create(null, project.id).id
        phone("a.txt").apply { parentFile.mkdirs() }.writeText("first\n")
        phone("src/main.py").apply { parentFile.mkdirs() }.writeText("print('hi')\n")
        val fingerprint = graph.ssh.probeFingerprint("127.0.0.1", server.port)
        graph.settingsRepository.saveSshHost(
            SshHost("h1", "build", "127.0.0.1", server.port, TestSshServer.USER, SshAuth.PASSWORD.id, fingerprint),
            password = TestSshServer.PASSWORD, privateKey = null, passphrase = null,
        )
    }

    suspend fun link(folder: String = "~/locus/app") {
        val preview = graph.remote.preview(project.folder, "h1", folder)
        graph.remote.link(project.id, project.folder, "h1", preview.folder)
    }

    /** New files on the phone: f00.txt … f19.txt, uploaded before [last] (sorted after them). */
    fun manyOnPhone(last: String) {
        repeat(20) { phone("f%02d.txt".format(it)).writeText("phone $it\n") }
        phone(last).apply { parentFile.mkdirs() }.writeText("last\n")
    }

    private val chatScope get() = ChatScopeSpec(project.id, project.folder, MemoryScope.PROJECT_AND_GLOBAL)

    private fun context() = ToolCallContext(
        conversationId = chatId, callId = "call-1", depth = 0, reviewer = null,
        changeOwner = ChangeOwner(chatId, "turn-1"), run = RunScope(project = chatScope),
    )

    suspend fun call(name: String, vararg args: Pair<String, Any>): ToolResult = withContext(ChatScope.element(chatScope) + context()) {
        graph.tools.registry[name]!!.execute(JsonObject(args.associate { (k, v) -> k to JsonPrimitive(v.toString()) }))
    }

    /** A call expected to fail: its result, or null when it threw. */
    suspend fun failing(name: String, vararg args: Pair<String, Any>): ToolResult? =
        runCatching { call(name, *args) }.getOrNull()?.takeUnless { it.isError }

    suspend fun changedPaths() = graph.changes.observe(chatId).first().map { it.path }.toSet()

    fun trash() = graph.workspace.trashEntries()

    fun trashed(path: String) = trash().filter { it.originalPath == "projects/app/$path" }.map { graph.workspace.trashPayload(it.id)!!.readText() }

    override fun close() {
        // Whatever a test made read-only, so the folder can go.
        dir.walkTopDown().forEach { it.setWritable(true); it.setReadable(true); it.setExecutable(true) }
        runCatching { server.close() }
        runCatching { ProcessBuilder("pkill", "-f", sshHome.path).start().waitFor() }
        scope.cancel()
        dev.locus.core.model.FileTrees.delete(dir)
    }

    companion object {
        /** chmod doesn't stop root, so the tests that rely on it don't run as root. */
        fun assumeNotRoot() = org.junit.Assume.assumeFalse("runs as root", System.getProperty("user.name") == "root")
    }
}
