package dev.locus.core.data.attention

import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.BudgetLimit
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitOption
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.agent.BudgetPause
import dev.locus.core.model.ToolRisk

/** Things that wait for the user, for the attention tests. */
internal object AttentionFixtures {
    fun approval(chat: String, call: String = "call-$chat") = ApprovalRequest(chat, call, "run_command", ToolRisk.EXECUTE, "Run ls", "{}")

    fun question(chat: String) = UserQuestion(chat, "q-$chat", "Which branch?", listOf("main", "dev"), false, true)

    val pause = BudgetPause(BudgetLimit.TOKENS, "Paused")

    val allowOnce = AcpPermissionOption("once", "Allow once", AcpOptionKind.ALLOW_ONCE)
    val always = AcpPermissionOption("always", "Always allow", AcpOptionKind.ALLOW_ALWAYS)
    val reject = AcpPermissionOption("no", "Reject", AcpOptionKind.REJECT_ONCE)

    fun permission(id: Long, title: String = "rm -rf build", kind: AcpToolKind = AcpToolKind.EXECUTE, options: List<AcpPermissionOption> = listOf(allowOnce, always, reject)) =
        ExternalPermission(id, AcpToolCall("t$id", title, kind), options)

    fun choiceForm(message: String = "Which database?", custom: Boolean = true) = AcpElicitation(
        AcpElicitation.Mode.FORM, message, sessionId = "s1",
        fields = listOfNotNull(
            AcpElicitField.Choice("question_0", "Database", options = listOf(AcpElicitOption("pg", "PostgreSQL"), AcpElicitOption("sqlite", "SQLite"))),
            AcpElicitField.Text("question_0_custom", "Other").takeIf { custom },
        ),
    )

    fun agentQuestion(id: Long, request: AcpElicitation = choiceForm()) = ExternalQuestion(id, request)
}
