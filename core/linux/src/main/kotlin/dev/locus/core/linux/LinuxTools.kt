package dev.locus.core.linux

import dev.locus.core.agent.CallMachine
import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.SavedOutput
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.agent.int
import dev.locus.core.agent.str
import dev.locus.core.agent.tools.CommandChangeTracker
import dev.locus.core.agent.tools.RemoteBackend
import dev.locus.core.agent.tools.RemoteTarget
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.LINUX_INSTALL_ACTION
import dev.locus.core.model.LINUX_INSTALL_PATH
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.serialization.json.JsonObject

/**
 * [remote] routes a project's commands to the SSH machine it's linked to (docs/design/remote-execution.md);
 * null, or a project without one, runs everything in Linux on the phone. [commandChanges] snapshots a
 * project's folder around run_command when the project asks for it (docs/design/shell-snapshots.md).
 */
fun linuxTools(linux: LinuxEnvironment, ws: Workspace, remote: RemoteBackend? = null, commandChanges: CommandChangeTracker? = null): List<Tool> =
    listOf(RunCommand(linux, ws, remote, commandChanges), ServiceStart(linux, ws, remote), ServiceStop(linux, remote), ServiceList(linux, remote))

/** The machine this call's project runs on, as [Tool.sendsOffPhone] reports it; null on the phone or when that can't be told. */
internal suspend fun RemoteBackend?.offPhone(): String? = this?.let { runCatching { it.target() }.getOrNull()?.alias }

/** What this call's project runs on, as [Tool.runsOn] reports it; null when the machine it is set to was removed. */
internal suspend fun RemoteBackend?.machine(): CallMachine? = try {
    this?.target()?.let { CallMachine.Remote(it.hostId, it.alias, it.folder) } ?: CallMachine.Phone
} catch (_: ToolException) {
    null
}

/**
 * The line a routed result carries after its status line, so the agent knows where it ran (the tool's
 * description talks about Linux on the phone, and stays the same for the cached prefix).
 */
internal fun remoteNote(target: RemoteTarget, sync: String): String =
    "[Ran on ${target.alias} in ${target.folder}, not on the phone: it's the user's own machine with its own tools (not Alpine; don't use apk). " +
        "The project's files were synced there first and changes come back after. $sync]"

/**
 * What run_command says about its saved output. The agent loop adds the line naming the file (see
 * [dev.locus.core.agent.LongOutput]); this only gives the size, and says when saving stopped short.
 */
internal fun savedOutputNote(bytes: Long, capped: Boolean): String =
    "[Long output (${bytes / 1024} KB${if (capped) ", saving stopped at ${LinuxEnvironment.MAX_SAVED_BYTES / 1024 / 1024} MB" else ""}): only its start and end are shown.]"

/**
 * Why [cwd] (a Linux path, `/workspace/...`) can't be a command's directory, or null when it can: a connected
 * folder isn't in Linux (docs/design/connected-folders.md), so a command or service can't start in one.
 */
internal fun connectedCwdProblem(ws: Workspace, cwd: String?): String? {
    val rel = cwd?.trim()?.removePrefix("/workspace")?.removePrefix("/")
    val c = ws.connected
    return if (rel != null && c != null && c.claims(rel)) c.notReachable(rel) else null
}

/** The project folder of the running call, or null outside projects: whose services the agent sees ([LinuxEnvironment.serviceStatusesIn]). */
internal fun serviceScope(): String? = dev.locus.core.agent.ChatScope.current()?.folder

/** The id of the agent's service [name] in this call's scope ([ServiceNames.id]). */
internal fun scopedServiceId(name: String): String = ServiceNames.id(serviceScope(), name)

/** A service's output for the agent: what the program printed is marked as outside text, like run_command's. */
internal fun serviceOutput(log: String): String = UntrustedContent.wrap(log, UntrustedContent.note("a service's output"))

/**
 * Why a Linux tool can't run yet, worded for the agent, or null when Linux is ready. The agent must
 * not install Linux itself: the download is third-party software from alpinelinux.org that
 * F-Droid hasn't checked, so only the user can opt in.
 */
internal fun linuxNotReadyMessage(status: LinuxStatus): String? = when (status) {
    LinuxStatus.Ready -> null
    is LinuxStatus.Unavailable -> "Linux isn't available on this phone: ${status.reason} Use other tools, or tell the user this task needs Linux."
    is LinuxStatus.Installing -> "Linux is being installed right now (${status.step}). Tell the user, and try again once they say it's finished."
    LinuxStatus.NotInstalled, is LinuxStatus.Failed ->
        "Linux isn't installed, so this command didn't run. Locus never installs it on its own: installing downloads Alpine Linux, " +
            "third-party programs from alpinelinux.org that F-Droid hasn't checked, so the user has to choose it. " +
            "Ask the user to install it from $LINUX_INSTALL_PATH (the \"$LINUX_INSTALL_ACTION\" button on the Workspace screen), " +
            "then try again once they say it's installed. Don't retry this tool before that."
}

private class RunCommand(
    private val linux: LinuxEnvironment,
    private val ws: Workspace,
    private val remote: RemoteBackend?,
    private val changes: CommandChangeTracker? = null,
) : Tool {
    override val risk = ToolRisk.EXECUTE
    override val spec = ToolSpec(
        "run_command",
        "Run a shell command in Locus's Linux system (Alpine Linux, runs on the phone, no root). " +
            "The workspace is mounted at /workspace and is the default directory, so files you create there are the same ones the file tools and the user see. " +
            "Install software with `apk add <package>` (e.g. python3, git, curl, nodejs, ffmpeg). Commands are non-interactive; output from both streams is returned. " +
            "Long output is shortened to its start and end, and all of it is saved to a file under ${SavedOutput.DIR} that you can search or read. " +
            "For servers and anything long-running (e.g. a dev server), use linux_service_start instead and read its output with linux_service_log.",
        ObjectSchema()
            .string("command", "Shell command for /bin/sh -c.")
            .string("cwd", "Working directory inside Linux. Defaults to /workspace.", required = false)
            .integer("timeout_seconds", "Stop the command after this long. Defaults to 120, max 1800.")
            .build(),
    )

    override fun describe(args: JsonObject) = describeText(args).english
    override fun describeText(args: JsonObject) = ApprovalLineText(ApprovalPhrase.RUN_COMMAND, "${args.str("command")}")

    override suspend fun sendsOffPhone(args: JsonObject): String? = remote.offPhone()
    override suspend fun runsOn(args: JsonObject): CallMachine? = remote.machine()

    /** A connected folder isn't in Linux: a command can't start in one (docs/design/connected-folders.md). */
    override suspend fun precheck(args: JsonObject): String? = connectedCwdProblem(ws, args.str("cwd"))

    /**
     * A remembered command rule matches a command run in a folder of the workspace (`cd app && npm test`,
     * cwd `/workspace/app`) only when that folder is plainly there: no symbolic link on the way, as for
     * folder rules (docs/design/remembered-approvals.md). /workspace is the chat's root in Linux.
     */
    override suspend fun indirectTarget(args: JsonObject): String? {
        val dir = dev.locus.core.agent.ApprovalScopes.commandCall(args)?.dir?.takeIf { it.isNotEmpty() } ?: return null
        return withContext(Dispatchers.IO) { runCatching { ws.indirection(dir) }.getOrElse { it.message ?: "The folder can't be checked." } }
    }

    override suspend fun execute(args: JsonObject): ToolResult {
        val target = remote?.target()
        // The project's folder is snapshotted around the command when its setting is on; the result is the same either way.
        if (target != null) return tracked { executeRemote(remote, target, args) }
        linuxNotReadyMessage(linux.status.value)?.let { return ToolResult.error(it) }
        return tracked { executeLocal(args) }
    }

    private suspend fun tracked(block: suspend () -> ToolResult): ToolResult = changes?.track(block) ?: block()

    private suspend fun executeLocal(args: JsonObject): ToolResult {
        val timeout = (args.int("timeout_seconds") ?: 120).coerceIn(1, 1800)
        val outDir = ws.resolve(SavedOutput.DIR)
        val started = System.nanoTime()
        // Output past what's kept in memory is only on disk, so the command saves it itself (scrubbed of
        // the secrets Locus gave it) and the agent loop names that file rather than saving its own copy.
        val result = linux.run(
            command = args.str("command").orEmpty(),
            cwd = args.str("cwd") ?: "/workspace",
            timeoutMs = timeout * 1000L,
            saveFullOutputTo = File(outDir, SavedOutput.name("run_command")),
        )
        // How long it ran, for the chat's verification card (and a hint to the agent about slow builds).
        val took = "%.1f s".format(java.util.Locale.ROOT, (System.nanoTime() - started) / 1e9)
        val status = when {
            result.timedOut -> "Stopped after ${timeout}s (timeout). If it needs longer, raise timeout_seconds, or run it with linux_service_start and follow it with linux_service_log."
            // Tell the user why rather than leave a bare 137: the agent passes the fix on.
            result.killedByAndroid -> "Exit code ${result.exitCode} ($took). ${AndroidKill.MESSAGE} Tell the user this; running it again with Locus open on screen may work."
            else -> "Exit code ${result.exitCode} ($took)."
        }
        val savedTo = result.savedTo?.let {
            withContext(Dispatchers.IO) { runCatching { SavedOutput.prune(outDir) } }
            ws.relative(it)
        }
        val saved = if (savedTo != null) savedOutputNote(result.savedBytes, result.savedCapped) + "\n" else ""
        // Output can carry anything a command fetched or read (web pages, package scripts, logs), so it's
        // marked like web pages; the status line stays outside.
        val body = UntrustedContent.wrap(result.output.ifBlank { "(no output)" }, UntrustedContent.note("command output"))
        return ToolResult("$status\n$saved$body" + connectedNote(args), isError = result.timedOut || result.exitCode != 0, savedTo = savedTo)
    }

    /** Said after a command that names a connected folder, which Linux can't see. */
    private fun connectedNote(args: JsonObject): String {
        val names = ws.connected?.mentionedIn(args.str("command").orEmpty()).orEmpty()
        if (names.isEmpty()) return ""
        return "\n\nNote: ${names.joinToString { "folders/$it" }} ${if (names.size == 1) "is a connected folder" else "are connected folders"} " +
            "(Android storage access, which Linux can't mount), so Linux doesn't see ${if (names.size == 1) "it" else "them"} at /workspace/folders. " +
            "Use the file tools there, or copy files into the workspace with copy_path first."
    }

    /** The same command on the project's machine; the result reads like a local one, plus where it ran. */
    private suspend fun executeRemote(remote: RemoteBackend, target: RemoteTarget, args: JsonObject): ToolResult {
        val timeout = (args.int("timeout_seconds") ?: 120).coerceIn(1, 1800)
        val outDir = ws.resolve(SavedOutput.DIR)
        val run = remote.run(target, args.str("command").orEmpty(), args.str("cwd") ?: "/workspace", timeout * 1000L, File(outDir, SavedOutput.name("run_command")))
        val note = remoteNote(target, run.syncNote)
        if (run.stillRunning) {
            return ToolResult(
                "Still running on ${target.alias} after ${timeout}s, as job ${run.jobId}. It keeps going there even if the phone sleeps or Locus closes.\n$note\n" +
                    "To wait for it and get its result, call run_command again with exactly the same command and cwd: it attaches to the running job instead of starting it again. " +
                    "Or read its output so far with linux_service_log (name \"${run.jobId}\").\n" +
                    UntrustedContent.wrap(run.output.ifBlank { "(no output yet)" }, UntrustedContent.note("command output")),
            )
        }
        val took = run.durationMs?.let { " (%.1f s)".format(java.util.Locale.ROOT, it / 1e3) }.orEmpty()
        val status = "Exit code ${run.exitCode}$took." + if (run.attached) " (Started by an earlier call; Locus waited for it and picked up its result.)" else ""
        val savedTo = run.savedTo?.let {
            withContext(Dispatchers.IO) { runCatching { SavedOutput.prune(outDir) } }
            ws.relative(it)
        }
        val saved = if (savedTo != null) savedOutputNote(run.savedBytes, run.savedCapped) + "\n" else ""
        val body = UntrustedContent.wrap(run.output.ifBlank { "(no output)" }, UntrustedContent.note("command output"))
        return ToolResult("$status\n$note\n$saved$body", isError = run.exitCode != 0, savedTo = savedTo)
    }
}

private class ServiceStart(private val linux: LinuxEnvironment, private val ws: Workspace, private val remote: RemoteBackend?) : Tool {
    override val risk = ToolRisk.EXECUTE
    override val spec = ToolSpec(
        "linux_service_start",
        "Start a long-running command in Linux in the background, e.g. a web server (`npx serve -l tcp://127.0.0.1:3000`, `python3 -m http.server 8000 --bind 127.0.0.1`, `npm run dev`). " +
            "It keeps running until stopped or until Locus closes. Bind servers to 127.0.0.1, so other devices on the network can't open them, and open them with browser_open at http://localhost:PORT to check them and let the user see them. " +
            "Starting a service with an existing name restarts it. Returns the first output after a few seconds.",
        ObjectSchema()
            .string("name", "Short name, e.g. \"web\".")
            .string("command", "Shell command.")
            .string("cwd", "Working directory. Defaults to /workspace.", required = false)
            .build(),
    )

    override fun describe(args: JsonObject) = describeText(args).english
    override fun describeText(args: JsonObject) = ApprovalLineText(ApprovalPhrase.START_SERVICE, "${args.str("name")}", "${args.str("command")}")

    override suspend fun sendsOffPhone(args: JsonObject): String? = remote.offPhone()
    override suspend fun runsOn(args: JsonObject): CallMachine? = remote.machine()

    /** A bad name, or a directory in a connected folder, is refused before the user is asked. */
    override suspend fun precheck(args: JsonObject): String? =
        ServiceNames.problem(nameOf(args)) ?: connectedCwdProblem(ws, args.str("cwd"))

    private fun nameOf(args: JsonObject) = args.str("name").orEmpty().trim().ifBlank { "service" }

    override suspend fun execute(args: JsonObject): ToolResult {
        val name = nameOf(args)
        precheck(args)?.let { return ToolResult.error(it) }
        remote?.target()?.let { target ->
            return remote.startService(target, name, args.str("command").orEmpty(), args.str("cwd") ?: "/workspace").toResult()
        }
        linuxNotReadyMessage(linux.status.value)?.let { return ToolResult.error(it) }
        val service = linux.startService(name, args.str("command").orEmpty(), args.str("cwd") ?: "/workspace")
        // The first output, after a few seconds or as soon as the service ends, whichever comes first.
        val ended = kotlinx.coroutines.runInterruptible(Dispatchers.IO) { service.process.waitFor(FIRST_OUTPUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }
        val log = serviceOutput(linux.serviceLog(service.id).orEmpty().ifBlank { "(no output yet)" })
        return if (!ended && linux.isAlive(service)) ToolResult("Service “$name” is running.\n$log")
        else ToolResult.error("Service “$name” exited right away (exit code ${runCatching { service.process.exitValue() }.getOrNull()}).\n$log")
    }

    private companion object {
        /** How long to wait for a service's first output. */
        const val FIRST_OUTPUT_MS = 4_000L
    }
}

private class ServiceStop(private val linux: LinuxEnvironment, private val remote: RemoteBackend?) : Tool {
    override val risk = ToolRisk.EXECUTE
    override val defaultPolicy = dev.locus.core.model.ToolPolicy.ALLOW
    override val spec = ToolSpec("linux_service_stop", "Stop a background service started with linux_service_start.", ObjectSchema().string("name", "Service name.").build())
    override fun describe(args: JsonObject) = "Stop “${args.str("name")}”"
    override suspend fun execute(args: JsonObject): ToolResult {
        remote?.target()?.let { return remote.stopService(it, args.str("name").orEmpty()).toResult() }
        val name = args.str("name").orEmpty()
        // Only this scope's service: another project's "web" isn't this chat's to stop.
        return if (linux.stopService(scopedServiceId(name))) ToolResult("Stopped.")
        else ToolResult.error("No service “$name”.")
    }
}

/** One line per service for the agent: running, crashed, finished, or ended by a restart of Locus (with what to do). */
internal fun describeService(s: LinuxEnvironment.ServiceStatus): String = when (s.state) {
    LinuxEnvironment.ServiceState.Running ->
        "${s.name} (running${if (s.autostart) "; the user set it to start when Locus opens" else ""}): ${s.command}"
    LinuxEnvironment.ServiceState.StoppedByRestart -> "${s.name} (stopped: Locus restarted since it was started, which ended it; " +
        (if (s.autostart) "the user set it to start when Locus opens, but it didn't; " else "") +
        "start it again with linux_service_start, or linux_service_stop to forget it): ${s.command}"
    LinuxEnvironment.ServiceState.KilledByAndroid ->
        "${s.name} (stopped: ${AndroidKill.MESSAGE} Tell the user this, then start it again with linux_service_start): ${s.command}"
    LinuxEnvironment.ServiceState.Crashed ->
        "${s.name} (crashed: exited with ${LinuxHealth.exitDescription(s.exitCode)}; its output below may say why): ${s.command}"
    LinuxEnvironment.ServiceState.Finished -> "${s.name} (stopped: exited with code 0): ${s.command}"
}

private class ServiceList(private val linux: LinuxEnvironment, private val remote: RemoteBackend?) : Tool {
    override val risk = ToolRisk.READ
    override val spec = ToolSpec(
        "linux_service_list",
        "List background services and the end of each one's output (to check a server's logs or errors).",
        ObjectSchema().build(),
    )
    override fun describe(args: JsonObject) = "List services"
    override suspend fun execute(args: JsonObject): ToolResult {
        remote?.target()?.let { return remote.listServices(it).toResult() }
        val services = linux.serviceStatusesIn(serviceScope())
        if (services.isEmpty()) return ToolResult("No background services.")
        return ToolResult(services.joinToString("\n\n") { s -> describeService(s) + "\n" + serviceOutput(linux.serviceLog(s.id, 1_500).orEmpty().ifBlank { "(no output)" }) })
    }
}

internal fun dev.locus.core.agent.tools.RemoteText.toResult() = ToolResult(text, isError = isError)
