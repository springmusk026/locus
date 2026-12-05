package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.agent.prompt.FileMentionSearch
import dev.locus.core.agent.tools.FileMentions
import dev.locus.core.data.repository.WorkspaceRepository
import dev.locus.core.designsystem.FileTypeIcon
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.model.ChatScopeSpec
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** What the composer's `@` list shows (docs/design/saved-prompts.md, "@ mentions"). */
@Immutable
sealed interface MentionState {
    /** No `@` search open. */
    data object Hidden : MentionState

    /** The folder's files are being listed (only the first time a search opens). */
    data object Loading : MentionState

    /** The best matches, best first. */
    data class Found(val paths: List<String>) : MentionState

    /** The folder has no files to offer. */
    data object NoFiles : MentionState

    /** Nothing matches; [capped] when only part of a huge folder was searched. */
    data class NoMatch(val capped: Boolean) : MentionState

    /** The folder couldn't be listed. */
    data object Failed : MentionState
}

/**
 * Files for the composer's `@` list: the chat's folder is listed off the main thread once when a search
 * opens (capped, [FileMentions]), then each change to what's typed is ranked after a short pause. Only
 * file names are read; picking one puts its path in the box and nothing is attached.
 */
@HiltViewModel
class ComposerMentionsViewModel @Inject constructor(private val workspace: WorkspaceRepository) : ViewModel() {
    private val _state = MutableStateFlow<MentionState>(MentionState.Hidden)
    val state: StateFlow<MentionState> = _state.asStateFlow()
    private var listing: Deferred<FileMentions.Listing?>? = null
    private var listedFor: ChatScopeSpec? = null
    private var search: Job? = null

    /** What's typed after `@` changed, in [scope]'s folder (null: the workspace); a null [query] closes the list. */
    fun search(scope: ChatScopeSpec?, query: String?) {
        search?.cancel()
        if (query == null) {
            // The next `@` lists again, so files made since are found.
            listing?.cancel()
            listing = null
            _state.value = MentionState.Hidden
            return
        }
        val files = listing?.takeIf { listedFor == scope } ?: list(scope)
        search = viewModelScope.launch {
            if (files.isCompleted) delay(DEBOUNCE_MS) else _state.value = MentionState.Loading
            val found = files.await()
            _state.value = if (found == null) MentionState.Failed else withContext(Dispatchers.Default) { stateFor(found, query) }
        }
    }

    private fun list(scope: ChatScopeSpec?): Deferred<FileMentions.Listing?> {
        listing?.cancel()
        listedFor = scope
        // A folder that can't be read gives null: the list says so and the user types the path.
        return viewModelScope.async { runCatching { workspace.mentionFiles(scope) }.getOrNull() }.also { listing = it }
    }

    companion object {
        /** Rows the list shows; typing more narrows it. */
        const val ROWS = 5

        /** The pause after a keystroke before ranking, so a fast typist isn't slowed down. */
        const val DEBOUNCE_MS = 120L

        /** What the list shows for [query] over [listing]. */
        fun stateFor(listing: FileMentions.Listing, query: String): MentionState {
            if (listing.paths.isEmpty()) return MentionState.NoFiles
            val ranked = FileMentionSearch.rank(listing.paths, query, ROWS)
            return if (ranked.isEmpty()) MentionState.NoMatch(listing.capped) else MentionState.Found(ranked)
        }
    }
}

/** The composer's hooks for `@` mentions; null where they aren't offered. */
@Immutable
internal class ComposerMentions(
    val state: MentionState,
    /** The chat is in a project: its files are the project's folder's. */
    val inProject: Boolean,
    /** What's typed after `@`, or null once no `@` search is open. */
    val search: (query: String?) -> Unit,
)

@Composable
internal fun rememberComposerMentions(viewModel: ComposerMentionsViewModel, scope: ChatScopeSpec?): ComposerMentions {
    val state by viewModel.state.collectAsStateWithLifecycle()
    return remember(viewModel, state, scope) { ComposerMentions(state, inProject = scope != null) { q -> viewModel.search(scope, q) } }
}

/**
 * The `@` list over the text box, styled like the `/` list: the best-matching files with their paths,
 * or why there are none. Tapping a file puts its path in the box.
 */
@Composable
internal fun MentionSuggestions(state: MentionState, inProject: Boolean, onPick: (String) -> Unit) {
    if (state == MentionState.Hidden) return
    ComposerSuggestionList(MENTION_TAG) {
        when (state) {
            is MentionState.Found -> state.paths.forEach { path ->
                val name = path.substringAfterLast('/')
                ListRow(
                    title = name,
                    subtitle = path,
                    onClick = { onPick(path) },
                    leading = { FileTypeIcon(name, isDirectory = false, size = IconSize.tile) },
                )
            }
            MentionState.Loading -> ListRow(
                title = stringResource(R.string.chat_mention_loading),
                leading = { IconTile(LocusIcons.Search) },
                trailing = { InlineSpinner() },
            )
            MentionState.NoFiles -> ListRow(
                title = stringResource(R.string.chat_mention_no_files),
                subtitle = stringResource(if (inProject) R.string.chat_mention_no_files_project else R.string.chat_mention_no_files_workspace),
                subtitleMaxLines = Int.MAX_VALUE,
                leading = { IconTile(LocusIcons.Folder) },
            )
            is MentionState.NoMatch -> ListRow(
                title = stringResource(R.string.chat_mention_no_match),
                subtitle = if (state.capped) {
                    stringResource(R.string.chat_mention_no_match_capped, formatCount(FileMentions.MAX_FILES))
                } else {
                    stringResource(R.string.chat_mention_no_match_body)
                },
                subtitleMaxLines = Int.MAX_VALUE,
                leading = { IconTile(LocusIcons.Search) },
            )
            MentionState.Failed -> ListRow(
                title = stringResource(R.string.chat_mention_failed),
                subtitle = stringResource(R.string.chat_mention_failed_body),
                subtitleMaxLines = Int.MAX_VALUE,
                leading = { IconTile(LocusIcons.Alert) },
            )
            MentionState.Hidden -> Unit
        }
    }
}

/** The `@` list, for tests. */
internal const val MENTION_TAG = "composer-mention"
