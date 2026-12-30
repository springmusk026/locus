package dev.locus.feature.chat.agents

import dev.locus.core.agent.StaleChecks
import dev.locus.core.agent.argumentsOf
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.ExternalTerminals
import dev.locus.core.markdown.code.CodeLanguage
import dev.locus.core.model.ReceiptCheck
import dev.locus.core.model.Verification
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The tests, builds and checks a coding agent's turn shows in its steps ([calls], in order), read as Locus reads its own:
 * the command, and its exit code where the agent gives one, else that the call failed or the runner's own count. A run
 * that says none of these isn't one. What the agent did after a pass marks it as a later change would (docs/design/task-receipt.md).
 */
internal fun agentChecks(calls: List<AcpToolCall>): List<ReceiptCheck> = calls.mapIndexedNotNull { i, call ->
    val command = call.takeIf { it.kind == AcpToolKind.EXECUTE }?.let(::commandOf) ?: return@mapIndexedNotNull null
    val o = outcome(call, command) ?: return@mapIndexedNotNull null
    val later = calls.drop(i + 1).filter { it.status == AcpToolStatus.COMPLETED || it.kind == AcpToolKind.EXECUTE }
    val passed = o.verdict == Verification.Verdict.PASSED
    val changed = if (passed) later.flatMap(::changedCode).distinct() else emptyList()
    ReceiptCheck(
        messageId = "", callId = call.id, kind = o.command.kind, passed = o.passed,
        uncertain = o.verdict == Verification.Verdict.UNCERTAIN,
        outdatedBy = changed,
        mayBeOutdated = passed && changed.isEmpty() && later.any(::mayChange),
        tests = o.tests,
        scope = Verification.scope(command),
        inChat = false,
    )
}

/** What the call runs: the input's command (Codex sends the shell's words, the script last), else its title. */
private fun commandOf(call: AcpToolCall): String {
    val sent = call.input?.let(::argumentsOf)?.let { it["command"] ?: it["cmd"] }
    val script = if (sent is JsonArray) sent.lastOrNull() else sent
    return (script as? JsonPrimitive)?.contentOrNull ?: call.title.trim().trim('`')
}

private fun outcome(call: AcpToolCall, command: String): Verification.Outcome? = Verification.detect(command)?.let { kind ->
    val terminal = call.content.filterIsInstance<AcpToolContent.Terminal>().lastOrNull { it.exitCode != null || it.signal != null }
    val texts = call.content.filterIsInstance<AcpToolContent.Text>()
    val output = terminal?.output ?: texts.joinToString("\n") { it.text }
    val status = when {
        ExternalTerminals.RAN_TOO_LONG in output -> "Stopped after"
        terminal != null -> terminal.exitCode?.let { "Exit code $it." }
        call.status == AcpToolStatus.FAILED -> "Exit code 1."
        else -> null
    }
    val read = Verification.parse(kind, "${status.orEmpty()}\n$output", isError = false, testSteps = Verification.testSteps(command), cut = terminal?.truncated ?: texts.any { it.cut })
    when {
        status != null -> read.copy(exitTrusted = Verification.exitTrusted(command))
        // Done, with no exit code: only the runner's own count says how it went. Stopped by someone: nothing does.
        else -> read.takeIf { terminal == null && call.status == AcpToolStatus.COMPLETED && it.tests != null }
    }
}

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
