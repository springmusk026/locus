package dev.locus.feature.chat.agents

import dev.locus.core.agent.StaleChecks
import dev.locus.core.agent.argumentsOf
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.ExternalTerminals
import dev.locus.core.markdown.code.CodeLanguage
import dev.locus.core.model.CheckFolder
import dev.locus.core.model.ReceiptCheck
import dev.locus.core.model.Verification
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The tests, builds and checks a coding agent's turn shows in its steps ([calls], in order), read as Locus reads its own:
 * the command, and its exit code where the agent gives one, else the runner's own count. A run that says none of these isn't
 * one: a call also counts as failed when it was refused or stopped. After a pass, though, such a call leaves the tests
 * unclear. What the agent did after a pass marks it as a later change would (docs/design/task-receipt.md).
 */
internal fun agentChecks(calls: List<AcpToolCall>): List<ReceiptCheck> {
    val folders = folders(calls)
    val read = calls.mapIndexedNotNull { i, call ->
        call.takeIf { it.kind == AcpToolKind.EXECUTE }?.let(::commandOf)?.let { command ->
            outcome(call, command)?.let { check(call, it, calls.drop(i + 1), CheckFolder.of(command, folders[i])) } ?: unread(call, command)
        }
    }
    return read.filterIndexed { i, c -> c.scope != null || read.take(i).lastOrNull { it.kind == c.kind }?.passed == true }
}

/** Where each of [calls] starts: an agent whose shell stays open moves it with a `cd` of its own. */
private fun folders(calls: List<AcpToolCall>): List<String> {
    var at = CheckFolder.WORKSPACE
    return calls.map { call ->
        val command = call.takeIf { it.kind == AcpToolKind.EXECUTE }?.let(::commandOf)
        val from = call.argument("cwd") ?: call.argument("workdir") ?: at
        if (command != null && call.status == AcpToolStatus.COMPLETED && CheckFolder.onlyMoves(command)) at = CheckFolder.of(command, from)
        from
    }
}

/** The check [call] was, as [o] tells, with the calls [after] it. */
private fun check(call: AcpToolCall, o: Verification.Outcome, after: List<AcpToolCall>, folder: String): ReceiptCheck {
    val later = after.filter { it.status == AcpToolStatus.COMPLETED || it.kind == AcpToolKind.EXECUTE }
    val passed = o.verdict == Verification.Verdict.PASSED
    val changed = if (passed) later.flatMap(::changedCode).distinct() else emptyList()
    return ReceiptCheck(
        messageId = "", callId = call.id, kind = o.command.kind, passed = o.passed,
        uncertain = o.verdict == Verification.Verdict.UNCERTAIN,
        outdatedBy = changed,
        mayBeOutdated = passed && changed.isEmpty() && later.any(::mayChange),
        tests = o.tests,
        scope = Verification.scope(commandOf(call)),
        place = folder,
        inChat = false,
    )
}

/** A check that failed as a call, with nothing that says whether it ran at all: it has no scope. */
private fun unread(call: AcpToolCall, command: String): ReceiptCheck? =
    Verification.detect(command)?.takeIf { call.status == AcpToolStatus.FAILED }?.let { ReceiptCheck("", call.id, it.kind, passed = true, uncertain = true, inChat = false) }

/** What the call runs: the input's command (Codex sends the shell's words, the script last), else its title. */
private fun commandOf(call: AcpToolCall): String = call.argument("command") ?: call.argument("cmd") ?: call.title.trim().trim('`')

private fun AcpToolCall.argument(name: String): String? {
    val sent = input?.let(::argumentsOf)?.get(name)
    return ((if (sent is JsonArray) sent.lastOrNull() else sent) as? JsonPrimitive)?.contentOrNull
}

private fun outcome(call: AcpToolCall, command: String): Verification.Outcome? = Verification.detect(command)?.let { kind ->
    val terminal = call.content.filterIsInstance<AcpToolContent.Terminal>().lastOrNull { it.exitCode != null || it.signal != null }
    val texts = call.content.filterIsInstance<AcpToolContent.Text>()
    val output = terminal?.output ?: texts.joinToString("\n") { it.text }
    val status = status(call, terminal, output)
    val read = Verification.parse(kind, "${status.orEmpty()}\n$output", isError = false, testSteps = Verification.testSteps(command), cut = terminal?.truncated ?: texts.any { it.cut })
    when {
        status != null -> read.copy(exitTrusted = Verification.exitTrusted(command))
        // Stopped by someone: nothing says how it went.
        terminal != null -> null
        else -> read.asCounted(call.status)
    }
}

/** How the command ended, in the words `run_command` uses; null when the agent doesn't say. */
private fun status(call: AcpToolCall, terminal: AcpToolContent.Terminal?, output: String): String? = when {
    ExternalTerminals.RAN_TOO_LONG in output -> "Stopped after"
    terminal != null -> terminal.exitCode?.let { "Exit code $it." }
    call.status == AcpToolStatus.FAILED -> EXIT.find(output)?.groupValues?.get(1)
    else -> null
}

/** Without an exit code only the runner's own count tells: a call also fails when it was refused or stopped. */
private fun Verification.Outcome.asCounted(status: AcpToolStatus): Verification.Outcome? = when (status) {
    AcpToolStatus.FAILED -> takeIf { failureCount > 0 || tally?.anyFailed == true }?.copy(passed = false)
    AcpToolStatus.COMPLETED -> takeIf { tests != null }
    else -> null
}

/** An agent's own status line, before the output. */
private val EXIT = Regex("\\A\\s*(?:```\\w*\\s*)?(Exit code -?\\d+)")

private fun changedCode(call: AcpToolCall): List<String> =
    if (call.kind !in CHANGES) emptyList() else call.locations.map { it.path }.ifEmpty { call.content.filterIsInstance<AcpToolContent.Diff>().map { it.path } }.filter { CodeLanguage.forFile(it) != null }

/** A later step that may have changed files without saying which. */
private fun mayChange(call: AcpToolCall): Boolean = when (call.kind) {
    AcpToolKind.EXECUTE -> StaleChecks.mayChange(commandOf(call))
    AcpToolKind.OTHER -> true
    in CHANGES -> call.locations.isEmpty() && call.content.none { it is AcpToolContent.Diff }
    else -> false
}

private val CHANGES = setOf(AcpToolKind.EDIT, AcpToolKind.DELETE, AcpToolKind.MOVE)
