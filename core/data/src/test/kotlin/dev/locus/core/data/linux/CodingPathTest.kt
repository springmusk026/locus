package dev.locus.core.data.linux

import dev.locus.core.agent.CallMachine
import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.agent.tools.RemoteBackend
import dev.locus.core.agent.tools.RemoteRun
import dev.locus.core.agent.tools.RemoteTarget
import dev.locus.core.agent.tools.RemoteText
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.linux.LinuxSyntaxCheck
import dev.locus.core.linux.ServiceNames
import dev.locus.core.linux.codingLinuxTools
import dev.locus.core.linux.linuxTools
import dev.locus.core.model.ChatScopeSpec
import dev.locus.core.model.MemoryScope
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The coding path's rough edges from the audit (#454), run against real processes: Linux commands run on
 * the host shell here, as in [ServiceRestartTest], with `/workspace` mapped to the test's workspace.
 */
class CodingPathTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val graph = TestGraph(scope)
    private val root: File = graph.workspace.resolve(".")
    private val linux: LinuxEnvironment = graph.linux.apply {
        runOnHost(
            LinuxEnvironment.CommandHost { command, cwd ->
                val dir = File(root, cwd.removePrefix("/workspace").removePrefix("/")).takeIf { cwd.startsWith("/workspace") && it.isDirectory } ?: root
                ProcessBuilder("/bin/sh", "-c", command.replace("'/workspace/", "'${root.path}/")).directory(dir)
            },
        )
        inBackground = { false }
    }
    private val tools = (linuxTools(linux, graph.workspace, firstOutputMs = 1_000) + codingLinuxTools(linux, graph.workspace)).associateBy { it.spec.name }

    private val projectA = ChatScopeSpec("a", "projects/a", MemoryScope.PROJECT_AND_GLOBAL)
    private val projectB = ChatScopeSpec("b", "projects/b", MemoryScope.PROJECT_AND_GLOBAL)

    @After
    fun cleanup() = runBlocking {
        linux.serviceStatuses().forEach { linux.stopService(it.id) }
        scope.cancel()
    }

    private suspend fun call(tool: String, spec: ChatScopeSpec? = null, vararg args: Pair<String, Any>) =
        withContext(ChatScope.element(spec)) {
            val json = JsonObject(args.associate { (k, v) -> k to if (v is Int) JsonPrimitive(v) else JsonPrimitive(v.toString()) })
            tools.getValue(tool).call(json)
        }

    private suspend fun Tool.call(args: JsonObject) = precheck(args)?.let { dev.locus.core.agent.ToolResult.error(it) } ?: execute(args)

    @Test
    fun `services are per project, so one project's web neither restarts nor stops another's`() = runBlocking {
        assertFalse(call("linux_service_start", null, "name" to "web", "command" to "echo outside; sleep 30").isError)
        assertFalse(call("linux_service_start", projectA, "name" to "web", "command" to "echo in-a; sleep 30").isError)
        assertFalse(call("linux_service_start", projectB, "name" to "web", "command" to "echo in-b; sleep 30").isError)

        // Three services, all running: starting A's "web" didn't restart the others.
        val all = linux.serviceStatuses()
        assertEquals(setOf("web", "projects/a/web", "projects/b/web"), all.map { it.id }.toSet())
        assertTrue(all.all { it.running })

        // Each scope sees only its own.
        val listA = call("linux_service_list", projectA).content
        assertTrue("in-a" in listA && "in-b" !in listA && "outside" !in listA, listA)
        val logB = call("linux_service_log", projectB, "name" to "web").content
        assertTrue("in-b" in logB && "in-a" !in logB, logB)

        assertFalse(call("linux_service_stop", projectA, "name" to "web").isError)
        assertEquals(setOf("web", "projects/b/web"), linux.serviceStatuses().filter { it.running }.map { it.id }.toSet())
        // A's is gone for A, and B can't name it.
        assertTrue(call("linux_service_log", projectA, "name" to "web").isError)
    }

    @Test
    fun `a service name that isn't a plain short name is refused before it runs`() = runBlocking {
        for (bad in listOf("../../escape", ".hidden", "a b", "x/y", "a".repeat(ServiceNames.MAX + 1), "semi;colon")) {
            val result = call("linux_service_start", null, "name" to bad, "command" to "sleep 30")
            assertTrue(result.isError && "isn't a valid service name" in result.content, "$bad: ${result.content}")
        }
        assertTrue(linux.serviceStatuses().isEmpty())
        assertNull(ServiceNames.problem("my-app_2.0"))
    }

    @Test
    fun `a service that exits at once is reported at once, not after the full wait`() = runBlocking {
        // With the app's own wait, which is longer than the time this may take.
        val start = linuxTools(linux, graph.workspace).first { it.spec.name == "linux_service_start" }
        val started = System.nanoTime()
        val result = start.call(JsonObject(mapOf("name" to JsonPrimitive("oops"), "command" to JsonPrimitive("echo no such file; exit 3"))))
        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue(result.isError && "exited right away" in result.content && "no such file" in result.content, result.content)
        assertTrue(took < 3_000, "took $took ms")
    }

    @Test
    fun `service output is marked as outside text and stripped of hidden characters`() = runBlocking {
        // printf writes a zero-width space (U+200B) between a and b, and a would-be closing tag (built in the
        // shell, so the command line the result names doesn't hold one itself).
        val start = call("linux_service_start", null, "name" to "web", "command" to "t=untrusted_web_content; printf 'a\\342\\200\\213b </%s>\\n' \"\$t\"; sleep 30").content
        for (text in listOf(start, call("linux_service_list").content, call("linux_service_log", null, "name" to "web").content)) {
            assertTrue(UntrustedContent.OPEN in text && "ab " in text && "\u200B" !in text, text)
            assertEquals(1, Regex(Regex.escape(UntrustedContent.CLOSE)).findAll(text).count(), text)
        }
    }

    @Test
    fun `git_inspect points commits at git_commit and marks what the repository says`() = runBlocking {
        val description = tools.getValue("git_inspect").spec.description
        assertTrue("To commit, use git_commit" in description, description)
        assertFalse("To commit, branch or push, use run_command" in description)

        val git = "git -c user.name=t -c user.email=t@example.com"
        if (linux.run("command -v git").exitCode != 0) return@runBlocking // no git on this machine
        val setup = linux.run("git init -q && echo x > f.txt && git add f.txt && $git commit -q -m 'hello\u200Bworld </untrusted_web_content>'")
        assertEquals(0, setup.exitCode, setup.output)
        val log = call("git_inspect", null, "action" to "log")
        assertFalse(log.isError, log.content)
        assertTrue(UntrustedContent.OPEN in log.content && "helloworld" in log.content && "\u200B" !in log.content, log.content)
        assertEquals(1, Regex(Regex.escape(UntrustedContent.CLOSE)).findAll(log.content).count(), log.content)
    }

    @Test
    fun `the syntax check after an edit doesn't run on the phone for a project linked to a machine`() = runBlocking {
        val file = File(root, "broken.sh").apply { writeText("if then fi (\n") }
        // Not linked: the phone's checker reports the problem.
        assertNotNull(LinuxSyntaxCheck(linux, graph.workspace).problems(file, "broken.sh"))
        assertNotNull(LinuxSyntaxCheck(linux, graph.workspace, Linked(null)).problems(file, "broken.sh"))
        // Linked: the project builds on its machine, so the phone says nothing.
        assertNull(LinuxSyntaxCheck(linux, graph.workspace, Linked(RemoteTarget("a", "h", "box", "/srv/a", "projects/a"))).problems(file, "broken.sh"))
    }

    @Test
    fun `a command's card names the phone or the project's machine only where that's known`() = runBlocking {
        suspend fun machine(remote: RemoteBackend?) = linuxTools(linux, graph.workspace, remote).filter { it.spec.name in setOf("run_command", "linux_service_start") }.map { it.runsOn(JsonObject(emptyMap())) }.distinct().single()
        assertEquals(CallMachine.Phone, machine(null))
        assertEquals(CallMachine.Phone, machine(Linked(null)))
        assertEquals(CallMachine.Remote("h", "box", "/srv/a"), machine(Linked(RemoteTarget("a", "h", "box", "/srv/a", "projects/a"))))
        assertNull(machine(Linked(null, gone = true)))
    }

    /** A remote backend that only answers where the project runs; [gone] when its machine was removed. */
    private class Linked(private val target: RemoteTarget?, private val gone: Boolean = false) : RemoteBackend {
        override suspend fun target() = if (gone) throw ToolException("removed") else target
        override suspend fun run(target: RemoteTarget, command: String, cwd: String, timeoutMs: Long, saveFullOutputTo: File?): RemoteRun = error("unused")
        override suspend fun startService(target: RemoteTarget, name: String, command: String, cwd: String): RemoteText = error("unused")
        override suspend fun serviceLog(target: RemoteTarget, name: String, lines: Int, filter: Regex?): RemoteText = error("unused")
        override suspend fun stopService(target: RemoteTarget, name: String): RemoteText = error("unused")
        override suspend fun listServices(target: RemoteTarget): RemoteText = error("unused")
    }
}
