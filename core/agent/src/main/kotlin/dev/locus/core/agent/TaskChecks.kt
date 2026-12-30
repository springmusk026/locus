package dev.locus.core.agent

import dev.locus.core.model.AuditEntry
import dev.locus.core.model.CheckFolder
import dev.locus.core.model.CommandCalls
import dev.locus.core.model.DiscoveryTools
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProjectRules
import dev.locus.core.model.ReceiptCheck
import dev.locus.core.model.ReviewAudit
import dev.locus.core.model.ToolPairs
import dev.locus.core.model.Verification

/**
 * The builds, tests and checks of a task, from every place it can run a command: the chat's own calls (here and over SSH),
 * its helpers' and its project's rules, which only the audit log has. What ran and can't be read is said to be unknown, so
 * a receipt never says that nothing was tested when something may have been (docs/design/task-receipt.md).
 */
internal object TaskChecks {
    /** One tool call of the task: [content] null when it never answered. [cut]: only the start of its result is kept. */
    class Ran(
        val messageId: String,
        val callId: String,
        val name: String,
        val args: String,
        val content: String?,
        val isError: Boolean,
        val startedAt: Long,
        val inChat: Boolean = true,
        val cut: Boolean = false,
    ) {
        val command: String? = CommandCalls.command(args)
        val answered: Boolean = content != null && CommandCalls.ran(content)

        fun call() = StaleChecks.Call(callId, name, command, CommandCalls.argument(args, "cwd"), if (name in CommandCalls.TOOLS) answered else !isError, messageId)
    }

    /** [checks] in the order they ran. [unknown]: something may have been tested, and nothing says how that went. */
    class Found(val checks: List<ReceiptCheck>, val unknown: Boolean)

    /** Tools that start a command and answer before it ends. */
    private val STARTS = setOf("linux_service_start", "ssh_job_start")

    /** A connector's tool that runs something by its name: "run_tests", "trigger_build". */
    private val RUNS = Regex("^(?:mcp|connector)_.*(?:test|build|lint|check|exec|command|shell|run)", RegexOption.IGNORE_CASE)

    /** The chat's own calls in [replies], with their [results]. */
    fun own(replies: List<Message>, results: Map<String, Part.ToolResult>, audit: List<AuditEntry>): List<Ran> {
        val started = audit.associate { it.callId to it.startedAt }
        return replies.flatMap { m ->
            m.toolCalls.map { c ->
                // Through call_tool counts too (docs/design/tool-discovery.md).
                val (name, args) = DiscoveryTools.unwrap(c.name, c.argumentsJson)
                val r = results[ToolPairs.key(m.id, c.id)]
                Ran(m.id, c.id, name, args, r?.content, r?.isError == true, started[c.id] ?: m.createdAt)
            }
        }
    }

    /** What [helpers] (their chats) and the rules of the chat's project ran, from the task's part of the [audit] log. */
    fun elsewhere(audit: List<AuditEntry>, helpers: Set<String>): List<Ran> =
        audit.filter { it.conversationId in helpers || it.toolName == ProjectRules.ENTRY }.map { e ->
            val (name, args) = if (e.toolName == ProjectRules.ENTRY) RULE to e.argumentsJson else DiscoveryTools.unwrap(e.toolName, e.argumentsJson)
            val content = ReviewAudit.split(e.resultPreview).second
            Ran(e.conversationId, e.callId, name, args, content, e.isError, e.startedAt, inChat = false, cut = content.length >= KEPT)
        }

    /** What [own] and [elsewhere] checked. The chat's own keep their order; the others go in by when they started. */
    fun of(own: List<Ran>, elsewhere: List<Ran>): Found {
        var latest = 0L
        val ordered = own.map { r -> maxOf(latest, r.startedAt).also { latest = it } to r } + elsewhere.map { it.startedAt to it }
        val all = (if (elsewhere.isEmpty()) ordered else ordered.sortedBy { it.first }).map { it.second }
        val checks = all.map(::check)
        val unknown = all.indices.any { i -> checks[i] == null && unread(all[i], checks.filterNotNull(), checks.drop(i + 1).filterNotNull()) }
        return Found(checks.filterNotNull(), unknown)
    }

    private fun check(r: Ran): ReceiptCheck? {
        val outcome = r.content?.takeIf { r.name in CommandCalls.TOOLS }?.let { Verification.ofRunCommand(r.args, it, r.isError) }
        return outcome?.let { o ->
            ReceiptCheck(
                r.messageId, r.callId, o.command.kind, o.passed,
                uncertain = o.verdict == Verification.Verdict.UNCERTAIN,
                tests = o.tests.takeUnless { r.cut },
                scope = r.command?.let(Verification::scope),
                place = "${o.host.orEmpty()}:${CheckFolder.of(r.command.orEmpty(), CommandCalls.argument(r.args, "cwd"))}",
                inChat = r.inChat,
            )
        }
    }

    /**
     * [r] may have tested something and no check tells: a test, a build or a check still going or cut off, unless a [later]
     * one of its kind was read; or a command Locus doesn't know, when nothing else in the task ([checks]) was read.
     */
    private fun unread(r: Ran, checks: List<ReceiptCheck>, later: List<ReceiptCheck>): Boolean {
        val command = r.command.orEmpty()
        val kind = Verification.detect(command)?.kind
        return when {
            !(r.answered || !r.isError) -> false
            r.name in CommandCalls.TOOLS || r.name in STARTS -> if (kind != null) later.none { it.kind == kind } else checks.isEmpty() && CheckGuess.mayCheck(command)
            else -> checks.isEmpty() && RUNS.containsMatchIn(r.name)
        }
    }

    /** A rule's command runs as run_command does. */
    private const val RULE = "run_command"

    /** The audit log keeps this much of a result (`AgentLoop`). */
    private const val KEPT = 500
}
