package dev.locus.feature.library

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.repository.Library
import dev.locus.core.data.repository.MemoryMatches
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.ErrorState
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote

/** What Library → Memory's search found, in place of the notes: how many, then the same rows as the list, or that none match. */
internal fun LazyListScope.memorySearchResults(
    state: MemorySearchState,
    notes: NotesView,
    onClear: () -> Unit,
    onRetry: () -> Unit,
) {
    when (state) {
        MemorySearchState.All -> Unit
        MemorySearchState.Failed -> item(key = "search-failed") {
            ErrorState(
                stringResource(R.string.library_memory_search_failed_title),
                stringResource(R.string.library_memory_search_failed_body),
                onRetry = onRetry,
                modifier = Modifier.fillParentMaxHeight(MESSAGE_SHARE).announced(),
            )
        }
        is MemorySearchState.Found -> if (state.matches.count == 0) {
            item(key = "search-none") {
                EmptyState(
                    stringResource(R.string.library_memory_search_none_title),
                    stringResource(R.string.library_memory_search_none_body, state.query),
                    Modifier.fillParentMaxHeight(MESSAGE_SHARE).announced(),
                    icon = LocusIcons.Search,
                ) { OutlinedButton(onClick = onClear) { Text(stringResource(R.string.library_memory_search_clear)) } }
            }
        } else {
            matches(state.matches, notes)
        }
    }
}

private fun LazyListScope.matches(found: MemoryMatches, notes: NotesView) {
    item(key = "search-count") {
        SectionNote(pluralStringResource(R.plurals.library_memory_search_count, found.count, found.count), Modifier.announced())
    }
    if (found.full) item(key = "search-full") { SectionNote(stringResource(R.string.library_memory_search_full, MemoryMatches.MAX)) }
    if (found.general.isNotEmpty()) {
        item(key = "search-general") { SectionLabel(stringResource(R.string.library_memory_general_label), large = true) }
        noteRows(found.general.map { MemoryTarget(it) }, notes)
    }
    found.projects.forEach { project ->
        item(key = "search-${project.projectId}") { SectionLabel(project.projectName, large = true) }
        noteRows(project.topics.map { MemoryTarget(it, project) }, notes)
    }
}

/** TalkBack reads the outcome when it changes, while the cursor stays in the field. */
private fun Modifier.announced() = semantics { liveRegion = LiveRegionMode.Polite }

/** Of the list's height, for a message in its middle. */
private const val MESSAGE_SHARE = 0.6f
