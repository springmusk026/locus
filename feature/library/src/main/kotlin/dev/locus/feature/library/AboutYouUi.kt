package dev.locus.feature.library

import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.ui.NoteText
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import dev.locus.core.designsystem.ProseField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.agent.home.LearnedProfile
import dev.locus.core.agent.home.MemoryProvenance
import dev.locus.core.data.repository.AboutYou
import dev.locus.core.data.repository.LearningRepository
import dev.locus.core.data.repository.LineRefusal
import dev.locus.core.data.repository.ProfileEntry
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.UiText
import dev.locus.core.ui.userText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** A line being added ([old] null) or edited, and why the last save was refused, or that it [failed]. */
data class LineEdit(val old: String?, val refusal: LineRefusal? = null, val failed: Boolean = false)

/**
 * Library → Memory → About you (docs/design/learning.md): the profile Locus keeps of the user, pausing learning,
 * and lessons from tasks that read outside content waiting for review.
 */
@HiltViewModel
class AboutYouViewModel @Inject constructor(private val learning: LearningRepository) : ViewModel() {
    /** Null while loading. */
    val state: StateFlow<AboutYou?> = learning.aboutYou.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _editing = MutableStateFlow<LineEdit?>(null)
    val editing: StateFlow<LineEdit?> = _editing.asStateFlow()

    private val _error = MutableStateFlow<LibraryError?>(null)

    /** The last change that failed, with a retry, until it's dismissed. */
    val error: StateFlow<LibraryError?> = _error.asStateFlow()

    fun dismissError() { _error.value = null }

    fun add() { _editing.value = LineEdit(null) }

    fun edit(line: String) { _editing.value = LineEdit(line) }

    fun closeEdit() { _editing.value = null }

    /** Saves the line being edited: closes the sheet, or keeps it open saying why it wasn't saved. */
    fun save(text: String) {
        val edit = _editing.value ?: return
        viewModelScope.launch {
            // The sheet stays open over a failure, with what was typed.
            _editing.value = orElse({ edit.copy(refusal = null, failed = true) }) {
                val refusal = if (edit.old == null) learning.add(text) else learning.edit(edit.old, text)
                if (refusal == null) null else edit.copy(refusal = refusal, failed = false)
            }
        }
    }

    /** A line written outside Locus: the user read it and keeps it as theirs. */
    fun keep(line: String) {
        change(_error) { learning.edit(line, line) }
    }

    fun forget(line: String) {
        change(_error) { learning.forget(line) }
    }

    fun forgetAll() {
        change(_error) { learning.forgetAll() }
    }

    fun setLearning(on: Boolean) {
        change(_error) { learning.setPaused(!on) }
    }

    fun keepLesson(id: String) {
        change(_error) { learning.keepLesson(id) }
    }

    fun dismissLesson(id: String) {
        change(_error) { learning.dismissLesson(id) }
    }
}

/** Makes a change; a failure (a full disk) is shown as [error], with a retry, instead of crashing the app. */
private fun ViewModel.change(error: MutableStateFlow<LibraryError?>, change: suspend () -> Unit) {
    viewModelScope.launch {
        orElse({ e ->
            error.value = LibraryError(
                UiText.Res(R.string.library_error_save_change),
                e.userText(UiText.Res(dev.locus.core.designsystem.R.string.common_error_generic)),
                retry = { error.value = null; change(error, change) },
            )
        }) { change() }
    }
}

/** What the About you section can do; [AboutYouViewModel]'s methods in the app, nothing in previews. */
internal class AboutYouActions(
    val add: () -> Unit = {},
    val edit: (String) -> Unit = {},
    val keep: (String) -> Unit = {},
    val forget: (String) -> Unit = {},
    val forgetAll: () -> Unit = {},
    val setLearning: (Boolean) -> Unit = {},
    val keepLesson: (String) -> Unit = {},
    val dismissLesson: (String) -> Unit = {},
    val openChat: (String) -> Unit = {},
)

internal fun AboutYouViewModel.actions(openChat: (String) -> Unit) = AboutYouActions(
    add = ::add, edit = ::edit, keep = ::keep, forget = ::forget, forgetAll = ::forgetAll, setLearning = ::setLearning,
    keepLesson = ::keepLesson, dismissLesson = ::dismissLesson, openChat = openChat,
)

/**
 * Library → Memory's About you: what Locus noted about the user, each line opening to where it came from with Edit and
 * Forget, how full it is, the Learn switch, and Forget everything (confirmed).
 */
@Composable
internal fun AboutYouSection(about: AboutYou, actions: AboutYouActions, modifier: Modifier = Modifier) {
    var forgettingAll by rememberSaveable { mutableStateOf(false) }
    var forgetting by rememberSaveable { mutableStateOf<String?>(null) }
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    Column(modifier.fillMaxWidth()) {
        SectionLabel(
            stringResource(R.string.library_about_title),
            action = stringResource(R.string.library_about_add).takeIf { !about.full },
            large = true,
            onAction = actions.add.takeIf { !about.full },
        )
        JoinedList {
            if (about.lines.isEmpty()) {
                piece {
                    ListRow(
                        stringResource(R.string.library_about_empty_title),
                        subtitle = stringResource(if (about.paused) R.string.library_about_empty_paused else R.string.library_about_empty_body),
                        subtitleMaxLines = Int.MAX_VALUE,
                    )
                }
            } else {
                about.lines.forEach { entry -> piece { ProfileLineRow(entry, onOpen = { open = entry.line.text }) } }
                piece { SizeRow(about) }
            }
            piece {
                SwitchRow(
                    stringResource(R.string.library_about_learn),
                    checked = !about.paused,
                    onCheckedChange = actions.setLearning,
                    subtitle = stringResource(if (about.paused) R.string.library_about_learn_paused else R.string.library_about_learn_on),
                )
            }
        }
        if (about.lines.isNotEmpty()) {
            SectionNote(stringResource(R.string.library_about_intro), Modifier.padding(top = Spacing.sm))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { forgettingAll = true }) { Text(stringResource(R.string.library_about_forget_all), color = Locus.colors.onCriticalContainer) }
            }
        }
    }
    SheetFor(about.lines.firstOrNull { it.line.text == open }) { entry ->
        ProfileLineSheet(entry, actions, onForget = { forgetting = entry.line.text }, onDismiss = { open = null })
    }
    ForgetSheets(forgettingAll, forgetting, actions, onClose = { forgettingAll = false; forgetting = null })
}

/** The confirmations: Forget everything ([all]) and Forget one [line]. */
@Composable
private fun ForgetSheets(all: Boolean, line: String?, actions: AboutYouActions, onClose: () -> Unit) {
    SheetWhen(all) {
        ConfirmSheet(
            title = stringResource(R.string.library_about_forget_all_title),
            message = stringResource(R.string.library_about_forget_all_body),
            confirmLabel = stringResource(R.string.library_about_forget_all_confirm),
            tone = Tone.Critical,
            onConfirm = { actions.forgetAll(); onClose() },
            onDismiss = onClose,
        )
    }
    SheetFor(line) {
        ConfirmSheet(
            title = stringResource(R.string.library_about_forget_title),
            message = it,
            confirmLabel = stringResource(R.string.library_memory_forget),
            tone = Tone.Critical,
            onConfirm = { actions.forget(it); onClose() },
            onDismiss = onClose,
        )
    }
}

/** Where a line came from, in words; null for one written outside Locus. */
@Composable
private fun originOf(entry: ProfileEntry): MemoryOriginView? =
    entry.line.origin?.let { memoryOriginView(LocalResources.current, MemoryProvenance(it.by, it.savedAt, it.chatId), entry.chat) }

/** One line and who saved it; when, and what can be done with it, once it's open. */
@Composable
private fun ProfileLineRow(entry: ProfileEntry, onOpen: () -> Unit) = LibraryRow(
    title = entry.line.text,
    subtitle = originOf(entry)?.who ?: stringResource(R.string.library_about_outside),
    onClick = onOpen,
    leading = { KindIcon(LibraryKind.MEMORY, contentDescription = null) },
    note = stringResource(R.string.library_memory_needs_look).takeIf { !entry.line.checked },
)

/** An open line: all of it, where it came from, then Edit and Forget (and Keep first for one changed outside Locus). */
@Composable
private fun ProfileLineSheet(entry: ProfileEntry, actions: AboutYouActions, onForget: () -> Unit, onDismiss: () -> Unit) {
    val line = entry.line
    val origin = originOf(entry)
    LocusSheet(stringResource(R.string.library_about_title), onDismiss) {
        if (!line.checked) Notice(stringResource(R.string.library_about_outside_body), Tone.Caution, title = stringResource(R.string.library_about_outside))
        NoteText(line.text)
        origin?.let { SupportingText(it.line(LocalResources.current)) }
        origin?.chat?.let { ChatLink(it, actions.openChat) }
        if (origin?.chatGone == true) SupportingText(stringResource(R.string.library_memory_chat_deleted))
        if (!line.checked) MainButton(stringResource(R.string.library_about_keep), { actions.keep(line.text) }, Modifier.fillMaxWidth())
        SheetActions(onRemove = onForget, remove = stringResource(R.string.library_memory_forget)) {
            TextButton(onClick = { actions.edit(line.text) }) { Text(stringResource(R.string.library_action_edit)) }
        }
    }
}

/** "1,240 of 2,500 characters", a meter, and what a full profile means. */
@Composable
private fun SizeRow(about: AboutYou) {
    val fraction = about.size.toFloat() / LearnedProfile.MAX_CHARS
    val used = stringResource(R.string.library_about_size, about.size, LearnedProfile.MAX_CHARS)
    Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        SupportingText(used)
        Meter(fraction.coerceIn(0f, 1f), tone = if (about.full) Tone.Caution else Tone.Brand, contentDescription = used)
        if (about.full) Text(stringResource(R.string.library_about_full), style = LocusType.supporting, color = Locus.colors.onCautionContainer)
    }
}

/** Add or edit one line: a single line of at most [LearnedProfile.MAX_LINE] characters, and why a save was refused. */
@Composable
internal fun LineEditSheet(edit: LineEdit, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var text by rememberSaveable(edit.old) { mutableStateOf(edit.old.orEmpty()) }
    val refusal = if (edit.failed) stringResource(R.string.library_error_save_change) else edit.refusal?.let { lineRefusalText(it) }
    LocusSheet(
        title = stringResource(if (edit.old == null) R.string.library_about_add_title else R.string.library_about_edit_title),
        subtitle = stringResource(R.string.library_about_edit_subtitle),
        onDismiss = onDismiss,
        action = stringResource(R.string.library_action_save),
        actionEnabled = text.isNotBlank() && text.length <= LearnedProfile.MAX_LINE,
        onAction = { onSave(text) },
    ) {
        ProseField(
            text, { text = it.replace('\n', ' ') },
            label = stringResource(R.string.library_about_line_label),
            singleLine = true,
            isError = refusal != null || text.length > LearnedProfile.MAX_LINE,
            supportingText = refusal ?: stringResource(R.string.library_about_line_count, text.length, LearnedProfile.MAX_LINE),
        )
    }
}

@Composable
private fun lineRefusalText(refusal: LineRefusal): String = stringResource(
    when (refusal) {
        LineRefusal.EMPTY -> R.string.library_about_refused_empty
        LineRefusal.TOO_LONG -> R.string.library_about_refused_long
        LineRefusal.SECRET -> R.string.library_about_refused_secret
        LineRefusal.FULL -> R.string.library_about_refused_full
        LineRefusal.GONE -> R.string.library_about_refused_gone
    },
)
