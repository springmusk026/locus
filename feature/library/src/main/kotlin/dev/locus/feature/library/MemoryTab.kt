package dev.locus.feature.library

import dev.locus.core.designsystem.joinedItems
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.data.repository.MemoryChat
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.ui.NoteText
import dev.locus.core.designsystem.shownChatTitle
import androidx.compose.ui.platform.LocalResources
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.MaterialTheme
import dev.locus.core.designsystem.ProseField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.repository.Library
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SearchField
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Tone
import androidx.compose.foundation.clickable
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.relativeTime
import dev.locus.core.designsystem.SectionLabel

/** The topic [key] ([MemoryTarget.key]) names in [library], or null once it's gone. */
private fun memoryTarget(library: Library, key: String?): MemoryTarget? {
    if (key == null) return null
    val projectId = key.substringBefore('/')
    val name = key.substringAfter('/')
    if (projectId.isEmpty()) return library.memory.firstOrNull { it.name == name }?.let { MemoryTarget(it) }
    val project = library.projectMemory.firstOrNull { it.projectId == projectId } ?: return null
    return project.topics.firstOrNull { it.name == name }?.let { MemoryTarget(it, project) }
}

@Composable
internal fun MemoryTab(
    library: Library,
    viewModel: LibraryViewModel,
    onOpenChat: (String) -> Unit,
    modifier: Modifier = Modifier,
    suggestNow: Boolean = false,
    about: AboutYouViewModel = hiltViewModel(),
) {
    // Saved by key, so an open sheet (and an edit in progress) comes back after a rotation.
    var editingKey by rememberSaveable { mutableStateOf<String?>(null) }
    // A "Noted" row's Edit opens its note (About you is at the top already), once.
    val opening by viewModel.opening.collectAsStateWithLifecycle()
    LaunchedEffect(opening) {
        opening?.let { key ->
            if (key != dev.locus.core.model.MemoryLink.PROFILE) editingKey = key
            viewModel.openMemory(null)
        }
    }
    // "About you" first (docs/design/learning.md): what Locus noted about the user, Learn on or paused, lessons to review.
    val aboutYou by about.state.collectAsStateWithLifecycle()
    val lineEdit by about.editing.collectAsStateWithLifecycle()
    val aboutActions = remember(about, onOpenChat) { about.actions(onOpenChat) }
    var forgettingKey by rememberSaveable { mutableStateOf<String?>(null) }
    var movingKey by rememberSaveable { mutableStateOf<String?>(null) }
    val editing = memoryTarget(library, editingKey)
    val forgetting = memoryTarget(library, forgettingKey)
    val moving = memoryTarget(library, movingKey)
    val aboutError by about.error.collectAsStateWithLifecycle()
    val noteActions = MemoryNoteActions(onEdit = { editingKey = it.key }, onForget = { forgettingKey = it.key }, onMove = { movingKey = it.key })
    val query by viewModel.memorySearch.query.collectAsStateWithLifecycle()
    val found by viewModel.memorySearch.state.collectAsStateWithLifecycle()
    // Above the two lists below: what they save may switch one for the other.
    MemoryTidyResults()
    MemorySuggestResults(openNow = suggestNow)
    var openKey by rememberSaveable { mutableStateOf<String?>(null) }
    val notes = NotesView(library, onOpen = { openKey = it.key })
    var openLesson by rememberSaveable { mutableStateOf<String?>(null) }
    val lessons = lessonsWaiting(aboutYou?.lessons.orEmpty(), onOpen = { openLesson = it })
    Column(modifier.fillMaxSize()) {
        aboutError?.let { ActionProblem(it, onDismiss = about::dismissError, Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)) }
        KindPage(Modifier.weight(1f)) {
            val hasNotes = library.memory.isNotEmpty() || library.projectMemory.isNotEmpty()
            if (hasNotes) item(key = "search") { SearchField(query, viewModel.memorySearch::search, stringResource(R.string.library_memory_search), Modifier.padding(bottom = Spacing.md)) }
            if (hasNotes && found != MemorySearchState.All) {
                memorySearchResults(found, notes, onClear = { viewModel.memorySearch.search("") }, onRetry = viewModel.memorySearch::retry)
            } else {
                waiting(lessons)
                aboutYou?.let { state -> item(key = "about") { AboutYouSection(state, aboutActions) } }
                allNotes(notes)
                // Never on their own: helper-model requests when tapped, then a review (docs/design/memory-approval.md, import-chats.md).
                item(key = "offers") { MemoryOffers(tidy = hasNotes) }
                item(key = "intro") { SectionNote(stringResource(R.string.library_memory_intro), Modifier.padding(top = Spacing.lg)) }
            }
        }
    }
    SheetFor(memoryTarget(library, openKey)) { target -> NoteSheet(target, library, onOpenChat, noteActions, onDismiss = { openKey = null }) }
    SheetFor(aboutYou?.lessons?.firstOrNull { it.proposal.id == openLesson }) { LessonSheet(it, aboutActions, onDismiss = { openLesson = null }) }
    SheetFor(lineEdit) { edit -> LineEditSheet(edit, onSave = about::save, onDismiss = about::closeEdit) }
    SheetFor(editing) { target ->
        val topic = target.topic
        var summary by rememberSaveable(target.key) { mutableStateOf(topic.summary) }
        var content by rememberSaveable(target.key) { mutableStateOf(topic.content) }
        LocusSheet(
            title = topic.name.replace('-', ' '),
            subtitle = target.project?.let { stringResource(R.string.library_memory_edit_subtitle_project, it.projectName) }
                ?: stringResource(R.string.library_memory_edit_subtitle),
            onDismiss = { editingKey = null },
            action = stringResource(R.string.library_action_save),
            actionEnabled = content.isNotBlank(),
            onAction = { viewModel.saveMemory(topic.name, summary, content, target.project?.projectId); editingKey = null },
        ) {
            ProseField(summary, { summary = it }, label = stringResource(R.string.library_memory_summary_label), singleLine = true)
            ProseField(content, { content = it }, label = stringResource(R.string.library_memory_note_label), minLines = 5)
        }
    }
    SheetFor(forgetting) { target ->
        ConfirmRemove(
            title = stringResource(R.string.library_memory_forget_title, target.topic.name.replace('-', ' ')),
            body = target.project?.let { stringResource(R.string.library_memory_forget_body_project, it.projectName) }
                ?: stringResource(R.string.library_memory_forget_body),
            action = stringResource(R.string.library_memory_forget),
            onDismiss = { forgettingKey = null },
            onConfirm = { viewModel.forgetMemory(target.topic.name, target.project?.projectId); forgettingKey = null },
        )
    }
    val replaces = library.memory.any { it.name == moving?.topic?.name }
    SheetFor(moving?.let { m -> m.project?.let { Triple(m, it, replaces) } }) { (target, project, replaces) ->
        LocusSheet(
            title = stringResource(R.string.library_memory_move_title, target.topic.name.replace('-', ' ')),
            subtitle = stringResource(if (replaces) R.string.library_memory_move_body_replaces else R.string.library_memory_move_body, project.projectName),
            onDismiss = { movingKey = null },
            action = stringResource(R.string.library_memory_move),
            actionTone = if (replaces) Tone.Caution else Tone.Brand,
            onAction = { viewModel.moveMemoryToGeneral(project.projectId, target.topic.name); movingKey = null },
        ) {}
    }
}

/** What the memory lists draw from: the library, and opening one note. */
internal class NotesView(val library: Library, val onOpen: (MemoryTarget) -> Unit)

/** Every note: general memory, then each project's. */
private fun LazyListScope.allNotes(notes: NotesView) {
    val library = notes.library
    item(key = "notes") { SectionLabel(stringResource(R.string.library_memory_notes_label), large = true) }
    when {
        library.memory.isNotEmpty() -> noteRows(library.memory.map { MemoryTarget(it) }, notes)
        else -> item(key = "none") {
            val nothing = library.projectMemory.isEmpty()
            JoinedList {
                piece {
                    if (nothing) ListRow(stringResource(R.string.library_memory_empty_title), subtitle = stringResource(R.string.library_memory_empty_body), subtitleMaxLines = Int.MAX_VALUE)
                    else ListRow(stringResource(R.string.library_memory_general_empty), titleMaxLines = Int.MAX_VALUE)
                }
            }
        }
    }
    library.projectMemory.forEach { project ->
        item(key = "project-${project.projectId}") { SectionLabel(project.projectName, large = true) }
        noteRows(project.topics.map { MemoryTarget(it, project) }, notes)
        item(key = "project-note-${project.projectId}") { SectionNote(stringResource(R.string.library_memory_project_note), Modifier.padding(top = Spacing.sm)) }
    }
}

/** One memory's topics; each opens to its note, where it came from, and its actions. */
internal fun LazyListScope.noteRows(topics: List<MemoryTarget>, notes: NotesView) = joinedItems(topics, key = { it.key }) { target ->
    val topic = target.topic
    val origin = topic.provenance?.let { memoryOriginView(LocalResources.current, it, it.chatId?.let(notes.library.memoryChats::get)) }
    LibraryRow(
        title = topic.name.replace('-', ' '),
        subtitle = topic.summary.ifBlank { stringResource(R.string.library_memory_no_summary) },
        onClick = { notes.onOpen(target) },
        leading = { KindIcon(LibraryKind.MEMORY, stringResource(if (target.project != null) R.string.library_memory_icon_project_note else R.string.library_memory_icon_note)) },
        note = origin?.warning?.let { stringResource(R.string.library_memory_needs_look) },
        fact = relativeTime(topic.modified),
    )
}

/** One note: what it says, who saved it, and its actions. */
@Composable
private fun NoteSheet(target: MemoryTarget, library: Library, onOpenChat: (String) -> Unit, actions: MemoryNoteActions, onDismiss: () -> Unit) {
    val topic = target.topic
    val origin = topic.provenance?.let { memoryOriginView(LocalResources.current, it, it.chatId?.let(library.memoryChats::get)) }
    LocusSheet(topic.name.replace('-', ' '), onDismiss, subtitle = topic.summary.ifBlank { stringResource(R.string.library_memory_no_summary) }) {
        origin?.warning?.let { Notice(it, Tone.Caution, title = stringResource(R.string.library_memory_needs_look)) }
        NoteText(topic.content)
        origin?.let { MemoryOrigin(it, onOpenChat) }
        SheetActions(onRemove = { actions.onForget(target) }, remove = stringResource(R.string.library_memory_forget)) {
            if (target.project != null) TextButton(onClick = { actions.onMove(target) }) { Text(stringResource(R.string.library_memory_move_to_general)) }
            TextButton(onClick = { actions.onEdit(target) }) { Text(stringResource(R.string.library_action_edit)) }
        }
    }
}

/**
 * Who saved a memory topic, when, and in which chat (tap to open it); a note saved while reading
 * outside content is flagged for checking.
 */
@Composable
private fun MemoryOrigin(origin: MemoryOriginView, onOpenChat: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        SupportingText(origin.line(LocalResources.current))
        origin.chat?.let { ChatLink(it, onOpenChat) }
        if (origin.chatGone) {
            SupportingText(stringResource(R.string.library_memory_chat_deleted))
        }
        origin.mergedFrom?.let { SupportingText(stringResource(R.string.library_memory_merged_from, it)) }
    }
}

/** "From “…”": opens the chat something was learned in, on a full 48dp target. */
@Composable
internal fun ChatLink(chat: MemoryChat, onOpenChat: (String) -> Unit) = Text(
    stringResource(R.string.library_memory_from_chat, shownChatTitle(chat.title)),
    Modifier.clickable(onClickLabel = stringResource(R.string.library_memory_open_chat)) { onOpenChat(chat.id) }
        .heightIn(min = Sizes.touchTarget).wrapContentHeight(Alignment.CenterVertically),
    style = LocusType.supporting,
    color = MaterialTheme.colorScheme.primary,
    maxLines = 2,
    overflow = TextOverflow.Ellipsis,
)
