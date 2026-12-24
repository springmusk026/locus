package dev.locus.core.data.acp

import dev.locus.core.agent.ToolException
import dev.locus.core.data.agent.ExternalRuns
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.linux.LinuxNotInstalledException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton

/** A sign-in running (or just ended) in Locus's Linux or on an SSH machine, for the sign-in sheet. */
data class AgentSignIn(
    val agentId: String,
    val phase: Phase = Phase.Starting,
    /** What the command asked for so far: the page, a code to type there, or a code to paste back. */
    val prompt: LoginPrompt = LoginPrompt(),
    /** A code was pasted and sent to the command; it's checking it. */
    val submitted: Boolean = false,
    /** The command asked for the code again after one was pasted: it wasn't accepted. */
    val refused: Boolean = false,
    /** The end of the command's output, without colours: shown when it fails. */
    val output: String = "",
    /** The machine it runs on; null: the phone. */
    val hostId: String? = null,
    /** It was stopped, but the machine didn't confirm that nothing of it still runs. */
    val mayStillRun: Boolean = false,
) {
    sealed interface Phase {
        /** The command is starting and hasn't printed a link yet. */
        data object Starting : Phase

        /** Waiting for the user: [prompt] says what to do. */
        data object Waiting : Phase

        /** The command finished or the sign-in file appeared: Locus checks it's there. */
        data object Verifying : Phase

        data object SignedIn : Phase

        /**
         * [message]: the line of the command's output that says why ([LoginOutput.headline]); [crash]: the signal it
         * died of, when it crashed ([LoginOutput.crashSignal]). Its whole output is [AgentSignIn.output].
         */
        data class Failed(val message: String, val code: Int? = null, val crash: String? = null) : Phase

        data object Cancelled : Phase
    }

    val running: Boolean get() = phase == Phase.Starting || phase == Phase.Waiting || phase == Phase.Verifying
}

/**
 * Starts a login program for [AgentSignIns], in Locus's Linux or (tests) a fake. [env] is added to
 * Linux's own environment: only flags such as NO_BROWSER, never a secret.
 */
interface LoginLauncher {
    /** A program it started was stopped, but nothing confirmed that it's gone. */
    val mayStillRun: Boolean get() = false

    suspend fun start(command: String, env: Map<String, String>): LoginProcess

    /** Runs a short shell command (a credential check, a sign-out); its exit code, or null when it couldn't run or timed out. */
    suspend fun run(command: String, timeoutMs: Long): Int?
}

/** An SSH machine a sign-in runs on: [open] connects to it and runs its block with that machine's launcher. */
class LoginMachine(val hostId: String, val open: suspend (tty: Boolean, block: suspend (LoginLauncher) -> Unit) -> Unit)

/** A running login program: its merged output, its input, and its end. */
interface LoginProcess {
    val output: InputStream
    fun write(text: String)
    fun exitCode(): Int?
    suspend fun stop()
}

/**
 * Signing agents in on the phone without the terminal (docs/design/external-agents.md, "Signing in"):
 * runs the vendor's own login command hidden in Locus's Linux, reads the link and code it prints
 * ([LoginOutput]), passes a pasted code to it, and knows it worked when the command exits 0 and the
 * agent's sign-in file is there ([ExternalAgentSpec.credentialCheck]). Locus never reads the file or
 * the tokens: it only asks the shell whether the file exists.
 *
 * One sign-in at a time. While it runs, the foreground service keeps Locus alive, so the command is
 * still there (with its callback server on 127.0.0.1) when the user comes back from the browser.
 */
@Singleton
class AgentSignIns internal constructor(
    private val launcher: LoginLauncher,
    private val runs: (String, Boolean) -> Unit,
    private val scope: CoroutineScope,
    private val pollMs: Long = 2_000,
    private val limitMs: Long = LIMIT_MS,
    private val exitGraceMs: Long = 5_000,
) {
    @Inject constructor(linux: LinuxEnvironment, runs: ExternalRuns, @ApplicationScope scope: CoroutineScope) :
        this(LinuxLoginLauncher(linux), runs::busy, scope)

    private val _current = MutableStateFlow<AgentSignIn?>(null)
    val current: StateFlow<AgentSignIn?> = _current.asStateFlow()

    /** Bumped when an agent's sign-in may have changed (signed in, signed out), so the Agents list checks again. */
    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> = _changes.asStateFlow()

    private var job: Job? = null

    /**
     * One sign-in's own state: its login program and what the output reader needs. Each start makes a new one, so a
     * sign-in that's ending (its login stopping, its reader taking the last output) never touches the next one's (#567).
     */
    private class Login(val agentId: String) {
        @Volatile var process: LoginProcess? = null
        @Volatile var tty = false

        /** The question last answered: it stays on screen in the output until the command prints more. */
        @Volatile var answered: String? = null

        /** The pasted code, kept out of the output shown when it fails (a terminal echoes what's typed). */
        @Volatile var pasted: String? = null

        /** How much output there has been, and how much there was when the code was pasted. */
        @Volatile var total = 0L
        @Volatile var pasteMark = 0L

        /** The output since the code was pasted, without the code itself (a terminal echoes it). */
        fun sincePaste(all: String): String {
            val n = (total - pasteMark).coerceIn(0L, all.length.toLong()).toInt()
            val tail = all.takeLast(n)
            return pasted?.let { tail.replace(it, "") } ?: tail
        }
    }

    /** The sign-in [current] shows; pasted codes and answers go to its login. */
    @Volatile private var login: Login? = null

    /** Changes [current] only while it's [mine]'s: a sign-in that was replaced leaves the new one's state alone. */
    private fun updateFor(mine: Login, change: (AgentSignIn) -> AgentSignIn) {
        synchronized(this) { if (login === mine) _current.update { s -> s?.takeIf { it.agentId == mine.agentId }?.let(change) ?: s } }
    }

    /** Whether [spec]'s sign-in is in place in Locus's Linux: true, false, or null when Locus can't tell. */
    suspend fun signedIn(spec: ExternalAgentSpec): Boolean? = spec.inLinux { credentials(launcher, spec.credentialCheck?.let(spec::onPhone)) }

    /** Starts [spec]'s login, on the phone or on [machine]; a running one for another agent or place is cancelled first. */
    fun start(spec: ExternalAgentSpec, machine: LoginMachine? = null) {
        val login = spec.login ?: return
        if (_current.value?.let { it.running && it.agentId == spec.id && it.hostId == machine?.hostId } == true) return
        val previous = job
        previous?.cancel()
        val mine = Login(spec.id)
        val replaced: Login?
        synchronized(this) {
            replaced = this.login
            this.login = mine
            _current.value = AgentSignIn(spec.id, hostId = machine?.hostId)
        }
        val key = RUN_KEY + spec.id
        job = scope.launch {
            runs(key, true)
            try {
                // The sign-in this one replaces ends first, its login stopped and its output read to the end (#567).
                previous?.let { awaitEnd(it) { replaced?.process } }
                if (machine == null) {
                    val owner = this
                    spec.inLinux { run(Commands(launcher, spec.onPhone(login.shellCommand()), spec.credentialCheck?.let(spec::onPhone)), login, mine, owner) }
                } else {
                    val owner = this
                    machine.open(login.tty) { on ->
                        // Stopped while the connection is still there: the login would go on running on the machine.
                        try {
                            run(Commands(on, login.machineCommand(), spec.machineCheck), login, mine, owner)
                        } finally {
                            withContext(NonCancellable) { mine.process?.stop() }
                            // Also for a login cancelled before it was handed over: only [on] knows of that one.
                            updateFor(mine) { it.copy(mayStillRun = on.mayStillRun) }
                        }
                    }
                }
            } catch (e: CancellationException) {
                updateFor(mine) { it.copy(phase = AgentSignIn.Phase.Cancelled) }
                throw e
            } catch (e: LinuxNotInstalledException) {
                fail(mine, e.message.orEmpty())
            } catch (e: ToolException) {
                // The machine couldn't be reached, refused, or its connection dropped.
                fail(mine, e.message.orEmpty())
            } finally {
                withContext(NonCancellable) {
                    // Its own login, never the one a newer sign-in started. Its output reader, a child of this job, then
                    // ends with the output.
                    mine.process?.stop()
                    runs(key, false)
                    _changes.update { it + 1 }
                }
            }
        }
    }

    /** Sends a code pasted from the vendor's page to the command waiting for it. */
    fun submit(code: String) {
        val text = code.trim().takeIf { it.isNotEmpty() && '\n' !in it }
        val mine = login
        val p = mine?.process
        if (text == null || p == null || _current.value?.phase != AgentSignIn.Phase.Waiting) return
        // A terminal (tty) reads Enter as a carriage return; a pipe as a line end.
        scope.launch(Dispatchers.IO) { runCatching { p.write(text + if (mine.tty) "\r" else "\n") } }
        mine.pasted = text
        mine.pasteMark = mine.total
        updateFor(mine) { it.copy(submitted = true, refused = false) }
    }

    /** Answers the yes/no question the command is waiting on ([LoginPrompt.question]). */
    fun answer(yes: Boolean) {
        val mine = login
        val p = mine?.process ?: return
        if (_current.value?.prompt?.question == null) return
        scope.launch(Dispatchers.IO) { runCatching { p.write((if (yes) "y" else "n") + if (mine.tty) "\r" else "\n") } }
        mine.answered = _current.value?.prompt?.question
        updateFor(mine) { it.copy(prompt = it.prompt.copy(question = null)) }
    }

    /** Cancel: stops the command. */
    fun cancel() {
        job?.cancel()
    }

    /** Closes a finished sign-in's sheet. */
    fun dismiss() {
        if (_current.value?.running != true) _current.value = null
    }

    /**
     * Signs [spec] out with the vendor's own command, or by removing its sign-in file where it has none
     * ([ExternalAgentSpec.signOut]). True when that ran and the sign-in is gone.
     */
    suspend fun signOut(spec: ExternalAgentSpec): Boolean {
        val command = spec.signOut ?: return false
        spec.inLinux { launcher.run(spec.onPhone(command), SIGN_OUT_TIMEOUT_MS) }
        _changes.update { it + 1 }
        return signedIn(spec) != true
    }

    /** What one sign-in runs, and with which launcher: the login, and the check that says whether it's signed in. */
    private class Commands(val on: LoginLauncher, val login: String, val check: String?)

    /** [commands]' login as [mine], its output read by a child of [owner], the sign-in's job (which so ends only once the output has). */
    private suspend fun run(commands: Commands, login: AgentLogin, mine: Login, owner: CoroutineScope) {
        val signedIn = suspend { credentials(commands.on, commands.check) }
        val before = signedIn()
        mine.tty = login.tty
        val p = commands.on.start(commands.login, login.env)
        mine.process = p
        val text = StringBuilder()
        val reader = owner.launch(Dispatchers.IO) { pump(p.output, mine, text) }
        val outcome = withTimeoutOrNull(limitMs) {
            while (isActive) {
                p.exitCode()?.let { return@withTimeoutOrNull it }
                // Polled only when it wasn't signed in before: a login that leaves the old file in place until it ends can't be told apart.
                if (before == false && signedIn() == true) {
                    updateFor(mine) { it.copy(phase = AgentSignIn.Phase.Verifying) }
                    // The file is there: give the command a moment to finish by itself, then it's done either way.
                    withTimeoutOrNull(exitGraceMs) { while (p.exitCode() == null) delay(POLL_EXIT_MS) }
                    return@withTimeoutOrNull 0
                }
                delay(pollMs)
            }
            null
        }
        // Let the reader take the last of the output before it's judged.
        withTimeoutOrNull(READ_GRACE_MS) { reader.join() }
        reader.cancel()
        val output = LoginOutput.clean(synchronized(text) { text.toString() }).let { o -> mine.pasted?.let { o.replace(it, "…") } ?: o }.trim().takeLast(OUTPUT_CHARS)
        updateFor(mine) { it.copy(output = output) }
        when (outcome) {
            null -> fail(mine, "", timedOut = true)
            0 -> {
                updateFor(mine) { it.copy(phase = AgentSignIn.Phase.Verifying) }
                if (signedIn() == false) fail(mine, LoginOutput.headline(output)) else updateFor(mine) { it.copy(phase = AgentSignIn.Phase.SignedIn) }
            }
            // "error: Already logged in, please logout with kiro-cli logout first" (Kiro): the sign-in is there, whatever Locus's check said.
            else -> if (LoginOutput.alreadySignedIn(output)) updateFor(mine) { it.copy(phase = AgentSignIn.Phase.SignedIn) } else fail(mine, LoginOutput.headline(output), outcome, crash = LoginOutput.crashSignal(output))
        }
    }

    private fun pump(input: InputStream, mine: Login, text: StringBuilder) {
        val chunk = ByteArray(BUFFER)
        runCatching {
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                val all = synchronized(text) {
                    text.append(String(chunk, 0, n, Charsets.UTF_8))
                    mine.total += n
                    if (text.length > KEEP_CHARS) text.delete(0, text.length - KEEP_CHARS)
                    text.toString()
                }
                val prompt = LoginOutput.read(all).let { p -> if (p.question != null && p.question == mine.answered) p.copy(question = null) else p }
                updateFor(mine) { s -> if (s.takesOutput(mine.agentId)) s.seen(prompt) { LoginOutput.refused(mine.sincePaste(all)) } else s }
            }
        }
    }

    private fun fail(mine: Login, message: String, code: Int? = null, timedOut: Boolean = false, crash: String? = null) {
        updateFor(mine) { it.copy(phase = AgentSignIn.Phase.Failed(if (timedOut) TIMED_OUT else message, code, crash)) }
    }

    companion object {
        /** [AgentSignIn.Phase.Failed]'s message when the 15 minutes ran out (device codes expire then). */
        const val TIMED_OUT = "@@timed-out"
        private const val RUN_KEY = "sign-in:"
        private const val SIGN_OUT_TIMEOUT_MS = 60_000L
        private const val READ_GRACE_MS = 1_000L

        /** How long a sign-in waits for the one it replaces to end ([awaitEnd]). */
        internal const val PREVIOUS_WAIT_MS = 3_000L
        private const val POLL_EXIT_MS = 100L
        private const val BUFFER = 4_096
        private const val KEEP_CHARS = 16_000
        private const val OUTPUT_CHARS = 4_000

        /** Device codes expire in 15 minutes; a sign-in can't outlast them. */
        private const val LIMIT_MS = 15 * 60_000L
    }
}

private const val CHECK_TIMEOUT_MS = 15_000L

/** Whether [check] finds the sign-in with [on]: true, false, or null when it can't be told. */
private suspend fun credentials(on: LoginLauncher, check: String?): Boolean? = when (check?.let { on.run(it, CHECK_TIMEOUT_MS) }) {
    0 -> true
    1 -> false
    else -> null
}

/**
 * Waits for a replaced sign-in's [previous] job, at most [AgentSignIns.PREVIOUS_WAIT_MS]. Its login is stopped at once
 * (its `finally`), but its output reader, a child of the job, ends only at the end of the output, and a helper the
 * login started can outlive it with the output still open. Then that output (of the login [replaced] gives) is closed, which ends a
 * read blocked on it, and the next sign-in starts anyway: the old reader can't change it (`updateFor`).
 */
private suspend fun awaitEnd(previous: Job, replaced: () -> LoginProcess?) {
    if (withTimeoutOrNull(AgentSignIns.PREVIOUS_WAIT_MS) { previous.join() } != null) return
    replaced()?.let { p -> withContext(Dispatchers.IO) { runCatching { p.output.close() } } }
}

/** Output still matters: it's [agentId]'s sign-in, running, and not already being checked. */
private fun AgentSignIn.takesOutput(agentId: String) = this.agentId == agentId && running && phase != AgentSignIn.Phase.Verifying

/** This sign-in after the command printed [prompt]; [refusedSincePaste] says whether it complained after the pasted code. */
private fun AgentSignIn.seen(prompt: LoginPrompt, refusedSincePaste: () -> Boolean): AgentSignIn {
    // An error after a pasted code, or a new link: the code wasn't accepted.
    val again = submitted && (prompt.url != this.prompt.url || refusedSincePaste())
    return copy(
        prompt = prompt,
        phase = if (prompt.url != null) AgentSignIn.Phase.Waiting else phase,
        submitted = submitted && !again,
        refused = again || (refused && !submitted),
    )
}

/** [LoginLauncher] in Locus's Linux: the command through `/bin/sh -c` with stdout and stderr merged. */
private class LinuxLoginLauncher(private val linux: LinuxEnvironment) : LoginLauncher {
    override suspend fun start(command: String, env: Map<String, String>): LoginProcess {
        // stderr into stdout: vendors print the link to either (Codex: stdout for the code, stderr for the rest).
        val process = linux.startPiped("exec 2>&1; $command", env)
        return object : LoginProcess {
            override val output: InputStream = process.inputStream
            override fun write(text: String) {
                process.outputStream.write(text.toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
            }
            override fun exitCode(): Int? = runCatching { process.exitValue() }.getOrNull()
            override suspend fun stop() = linux.stopPiped(process)
        }
    }

    override suspend fun run(command: String, timeoutMs: Long): Int? = runCatching {
        val result = linux.run(command, timeoutMs = timeoutMs, maxChars = 2_000)
        result.exitCode.takeUnless { result.timedOut }
    }.getOrElse { if (it is CancellationException) throw it else null }
}
