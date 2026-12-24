package dev.locus.feature.chat.agents

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import dev.locus.core.data.acp.AcpCommand
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.ui.UsageTarget
import dev.locus.core.ui.rememberOpenUsage
import dev.locus.feature.chat.SlashCommand

/*
 * A coding agent's chat's ways to Usage & limits (docs/design/usage-limits.md, "Ways in"): `/usage`, the usage
 * sheet's link and the one on a limit's error. A normal chat's are in ChatUsage.kt.
 */

/** The page with this chat's agent first; on a computer, with its name, as its plan may be another account's. */
internal val ExternalChatHeader.usageTarget: UsageTarget
    get() = UsageTarget(agentId = spec.id, host = (where as? ExternalWhere.Ssh)?.hostLabel)

/** Locus's command for Usage & limits here: the [words] the agent leaves free (never empty; the first is shown), and [open]. */
@Immutable
internal class UsageCommand(val words: List<String>, val open: () -> Unit)

/** `/usage` and `/limits`, without those [commands] has: a word the agent uses is always the agent's. */
internal fun freeUsageWords(commands: List<AcpCommand>): List<String> =
    (listOf(SlashCommand.USAGE.word) + SlashCommand.USAGE.aliases).filter { w -> commands.none { it.word.equals(w, ignoreCase = true) } }

/**
 * Whether the agent has said what its commands are. Not while it first starts: a `/usage` sent then may be its own, so it
 * waits for the agent as any message does.
 */
internal val ExternalChatState.commandsKnown: Boolean get() = commands.isNotEmpty() || !connecting

/** The chat's [UsageCommand]; null where the agent has both words, or the app offers no page. */
@Composable
internal fun rememberUsageCommand(header: ExternalChatHeader, commands: List<AcpCommand>): UsageCommand? {
    val open = rememberOpenUsage()
    val target = header.usageTarget
    return remember(open, target, commands) {
        val words = freeUsageWords(commands)
        if (open == null || words.isEmpty()) null else UsageCommand(words) { open(target) }
    }
}
