package dev.locus.feature.chat

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import java.util.Locale

/**
 * The composer's built-in `/` commands (docs/design/saved-prompts.md, "Built-in commands"), listed after
 * the saved prompts and `/btw`. The first five open what the chat already has (its changes, Rewind
 * here, the context sheet, Usage & limits, Summarise); the last three put a fixed prompt in the box for the user to send
 * or change. None sends anything by itself, and none changes the tools or the prompt the chat started with.
 */
internal enum class SlashCommand(val word: String, val aliases: List<String> = emptyList()) {
    /** Opens the chat's changes: every turn's changes card, newest first. */
    DIFF("diff", listOf("changes")),

    /** Opens Rewind here's confirm sheet on the last message the user sent. */
    REWIND("rewind"),

    /** Opens the context sheet: what filled the model's context in the last request, part by part. */
    CONTEXT("context"),

    /** Opens Usage & limits with the chat's provider first (docs/design/usage-limits.md). */
    USAGE("usage", listOf("limits")),

    /** Summarises the conversation now, as + → Summarise does. */
    SUMMARISE("summarise", listOf("summarize", "compact")),

    /** Asks for a review of the uncommitted changes (git_inspect). */
    REVIEW("review"),

    /** Asks for the project's tests to be found, run and fixed (project_info). */
    TEST("test", listOf("tests")),

    /** Asks for the project folder's AGENTS.md to be written or brought up to date (project_info). */
    INIT("init"),
    ;

    /** True for commands that only fill the box ([prompt]); the others act at once. */
    val fillsBox: Boolean get() = this == REVIEW || this == TEST || this == INIT
}

/** What decides which commands a chat offers. */
internal data class CommandContext(
    /** The chat belongs to a project, whose folder holds the code the prompt commands talk about. */
    val inProject: Boolean = false,
    /** The shown branch has a changes card. */
    val hasChanges: Boolean = false,
    /** The last message the user sent, when Rewind here can go back to it now; null otherwise. */
    val rewindTo: String? = null,
    /** Summarise is possible now (not while the agent works, and only once there's something to summarise). */
    val canSummarise: Boolean = false,
)

/** Which commands make sense, and which match what's typed after `/`. */
internal object SlashCommands {
    /** The commands [context] makes sense for, in the list's order. */
    fun available(context: CommandContext): List<SlashCommand> = buildList {
        if (context.hasChanges) add(SlashCommand.DIFF)
        if (context.rewindTo != null) add(SlashCommand.REWIND)
        // Every chat: before anything is sent it says so, and the header's meter is hidden until then.
        add(SlashCommand.CONTEXT)
        add(SlashCommand.USAGE)
        if (context.canSummarise) add(SlashCommand.SUMMARISE)
        // Code review, tests and a project's instructions are about a project's folder: a chat outside
        // projects has the whole workspace, which is no one codebase.
        if (context.inProject) addAll(listOf(SlashCommand.REVIEW, SlashCommand.TEST, SlashCommand.INIT))
    }

    /** Those of [available] whose word (or another name for it) starts with [query], ignoring case. */
    fun matching(available: List<SlashCommand>, query: String): List<SlashCommand> {
        val q = query.lowercase(Locale.ROOT)
        return available.filter { c -> (listOf(c.word) + c.aliases).any { it.startsWith(q) } }
    }

    /** The last message the user sent on the shown branch, if Rewind here is offered on it now. */
    fun rewindTarget(items: List<ChatItem>, actions: Map<String, MessageActions>, running: Boolean): String? =
        items.lastOrNull { it is ChatItem.User }?.key?.takeIf { key -> !running && (actions[key] ?: MessageActions()).rewind == null }
}

/** The composer's hooks for built-in commands: what's offered here, and what a command that acts does. */
@Immutable
internal class ComposerCommands(val available: List<SlashCommand>, val run: (SlashCommand) -> Unit)

/** The prompt a box-filling command puts in the box; null for one that acts. */
@StringRes
internal fun SlashCommand.prompt(): Int? = when (this) {
    SlashCommand.REVIEW -> R.string.chat_command_review_prompt
    SlashCommand.TEST -> R.string.chat_command_test_prompt
    SlashCommand.INIT -> R.string.chat_command_init_prompt
    else -> null
}

@StringRes
internal fun SlashCommand.description(): Int = when (this) {
    SlashCommand.DIFF -> R.string.chat_command_diff
    SlashCommand.REWIND -> R.string.chat_command_rewind
    SlashCommand.CONTEXT -> R.string.chat_command_context
    SlashCommand.USAGE -> R.string.chat_command_usage
    SlashCommand.SUMMARISE -> R.string.chat_command_summarise
    SlashCommand.REVIEW -> R.string.chat_command_review
    SlashCommand.TEST -> R.string.chat_command_test
    SlashCommand.INIT -> R.string.chat_command_init
}

internal fun SlashCommand.icon(): ImageVector = when (this) {
    SlashCommand.DIFF -> LocusIcons.Code
    SlashCommand.REWIND -> LocusIcons.Restore
    SlashCommand.CONTEXT -> LocusIcons.Layers
    SlashCommand.USAGE -> LocusIcons.Gauge
    SlashCommand.SUMMARISE -> LocusIcons.Compact
    SlashCommand.REVIEW -> LocusIcons.Search
    SlashCommand.TEST -> LocusIcons.Play
    SlashCommand.INIT -> LocusIcons.Note
}

/**
 * `/diff`: this chat's changes in one place, every turn's changes card newest first, each with its
 * diffs, edit history and Undo as in the transcript (docs/design/change-tracking.md).
 */
@Composable
internal fun ChatChangesSheet(cards: List<ChatItem.Changes>, actions: ChangeActions, onDismiss: () -> Unit) {
    LocusSheet(
        title = stringResource(R.string.chat_changes_sheet_title),
        subtitle = pluralStringResource(R.plurals.chat_changes_sheet_turns, cards.size, cards.size),
        onDismiss = onDismiss,
    ) {
        cards.asReversed().forEach { ChangesCard(it, actions) }
    }
}
