package dev.locus.feature.chat.agents

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AcpCommand
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.model.SavedPrompt
import dev.locus.feature.chat.ComposerPrompts
import dev.locus.feature.chat.NoSavedPromptsRow
import dev.locus.feature.chat.R
import dev.locus.feature.chat.SavedPromptRows
import dev.locus.feature.chat.slashPrompts
import java.util.Locale

/** What an agent chat's `/` list shows of the saved [prompts] for [query]: [matches], or the way to make the first one ([none]). */
@Immutable
internal class AgentPromptMatches(val prompts: ComposerPrompts, val query: String, val matches: List<SavedPrompt>) {
    val none: Boolean get() = prompts.list.isEmpty() && query.isEmpty()
}

/** The saved prompts for [query] (null: the box isn't a `/` word), the agent's [commands] winning a shared name; null when there's nothing to show. */
@Composable
internal fun rememberAgentPromptMatches(prompts: ComposerPrompts?, commands: List<AcpCommand>, query: String?): AgentPromptMatches? =
    remember(prompts, commands, query) {
        if (prompts == null || query == null) {
            null
        } else {
            val taken = commands.map { it.word.lowercase(Locale.ROOT) }.toSet()
            AgentPromptMatches(prompts, query, slashPrompts(prompts.list, query, taken)).takeIf { it.none || it.matches.isNotEmpty() }
        }
    }

/** The saved prompts under their own heading, a pick filling the box in place of the `/` search; with none saved, the way to make one. */
@Composable
internal fun AgentPromptRows(found: AgentPromptMatches) {
    if (found.none) {
        NoSavedPromptsRow { found.prompts.open("/" + found.query) }
    } else {
        SectionLabel(stringResource(R.string.chat_composer_slash_none_title))
        SavedPromptRows(found.matches) { p -> found.prompts.pick(p, "/" + found.query, true) }
    }
}
