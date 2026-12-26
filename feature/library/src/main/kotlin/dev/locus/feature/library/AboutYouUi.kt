package dev.locus.feature.library

import dev.locus.core.designsystem.shownChatTitle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import dev.locus.core.data.repository.LessonEntry
import dev.locus.core.data.repository.LineRefusal
import dev.locus.core.data.repository.ProfileEntry
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.ExpandableRow
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.ui.userText
import dev.locus.core.designsystem.IconTile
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
 * The top of Library → Memory: what Locus noted about the user, each line with where it came from (tap to open:
 * Edit, Forget), how full it is, the Learn switch, and Forget everything (confirmed).
 */
@Composable
internal fun AboutYouSection(about: AboutYou, actions: AboutYouActions, modifier: Modifier = Modifier) {
    var forgettingAll by rememberSaveable { mutableStateOf(false) }
    var forgetting by rememberSaveable { mutableStateOf<String?>(null) }
    Column(modifier.fillMaxWidth()) {
        SectionLabel(
            stringResource(R.string.library_about_title),
            action = stringResource(R.string.library_about_add).takeIf { !about.full },
            onAction = actions.add.takeIf { !about.full },
        )
        // Empty, the row below says what this is; the note and the meter would only push the notes down.
        if (about.lines.isNotEmpty()) SectionNote(stringResource(R.string.library_about_intro))
        CardGroup {
            if (about.lines.isEmpty()) {
                ListRow(
                    stringResource(R.string.library_about_empty_title),
                    subtitle = stringResource(if (about.paused) R.string.library_about_empty_paused else R.string.library_about_empty_body),
                    subtitleMaxLines = 4,
                    leading = { IconTile(LocusIcons.Sparkle) },
                )
            } else {
                about.lines.forEachIndexed { i, entry ->
                    if (i > 0) GroupDivider(inset = Insets.iconRow)
                    ProfileLineRow(entry, actions, onForget = { forgetting = entry.line.text })
                }
            }
            if (about.lines.isNotEmpty()) {
                GroupDivider()
                SizeRow(about)
            }
            GroupDivider()
            SwitchRow(
                stringResource(R.string.library_about_learn),
                checked = !about.paused,
                onCheckedChange = actions.setLearning,
                subtitle = stringResource(if (about.paused) R.string.library_about_learn_paused else R.string.library_about_learn_on),
            )
        }
        if (about.lines.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { forgettingAll = true }) { Text(stringResource(R.string.library_about_forget_all), color = Locus.colors.critical) }
            }
        }
        if (about.lessons.isNotEmpty()) LessonsToReview(about.lessons, actions)
    }
    ForgetSheets(forgettingAll, forgetting, actions, onClose = { forgettingAll = false; forgetting = null })
}

/** The confirmations: Forget everything ([all]) and Forget one [line]. */
@Composable
private fun ForgetSheets(all: Boolean, line: String?, actions: AboutYouActions, onClose: () -> Unit) {
    if (all) {
        ConfirmSheet(
            title = stringResource(R.string.library_about_forget_all_title),
            message = stringResource(R.string.library_about_forget_all_body),
            confirmLabel = stringResource(R.string.library_about_forget_all_confirm),
            tone = Tone.Critical,
            onConfirm = { actions.forgetAll(); onClose() },
            onDismiss = onClose,
        )
    }
    line?.let {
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

/** One line: its text, where it came from; open, Edit and Forget (and Keep for a line changed outside Locus). */
@Composable
private fun ProfileLineRow(entry: ProfileEntry, actions: AboutYouActions, onForget: () -> Unit) {
    val resources = LocalResources.current
    val line = entry.line
    val origin = line.origin?.let { memoryOriginView(resources, MemoryProvenance(it.by, it.savedAt, it.chatId), entry.chat) }
    ExpandableRow(
        title = line.text,
        // Who saved it fits on a line; when shows once the line is open.
        subtitle = origin?.who ?: stringResource(R.string.library_about_outside),
        icon = LocusIcons.Note,
        badge = stringResource(R.string.library_memory_needs_look).takeIf { !line.checked },
        expandKey = null,
    ) {
        SelectionContainer { Text(line.text, style = LocusType.rowSupporting) }
        origin?.let { SupportingText(stringResource(R.string.library_memory_origin, it.who, it.date)) }
        origin?.chat?.let { chat ->
            Text(
                stringResource(R.string.library_memory_from_chat, shownChatTitle(chat.title)),
                Modifier.clickable(onClickLabel = stringResource(R.string.library_memory_open_chat)) { actions.openChat(chat.id) }
                    .heightIn(min = Sizes.touchTarget).wrapContentHeight(Alignment.CenterVertically),
                style = LocusType.supporting,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
        if (origin?.chatGone == true) SupportingText(stringResource(R.string.library_memory_chat_deleted))
        if (!line.checked) Text(stringResource(R.string.library_about_outside_body), style = LocusType.supporting, color = Locus.colors.onCautionContainer)
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.End), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            if (!line.checked) TextButton(onClick = { actions.keep(line.text) }) { Text(stringResource(R.string.library_about_keep)) }
            TextButton(onClick = { actions.edit(line.text) }) { Text(stringResource(R.string.library_action_edit)) }
            TextButton(onClick = onForget) { Text(stringResource(R.string.library_memory_forget), color = Locus.colors.critical) }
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

/** Lessons a task that read outside content wanted to keep: Keep (saved, marked) or Dismiss. */
@Composable
private fun LessonsToReview(lessons: List<LessonEntry>, actions: AboutYouActions) {
    val resources = LocalResources.current
    SectionLabel(stringResource(R.string.library_lessons_title))
    SectionNote(stringResource(R.string.library_lessons_intro))
    CardGroup {
        lessons.forEachIndexed { i, entry ->
            if (i > 0) GroupDivider(inset = Insets.iconRow)
            val p = entry.proposal
            ExpandableRow(
                title = p.topic.replace('-', ' '),
                subtitle = p.summary.ifBlank { stringResource(R.string.library_memory_no_summary) },
                icon = LocusIcons.Note,
                badge = stringResource(R.string.library_memory_needs_look),
                expandKey = null,
            ) {
                Text(
                    stringResource(R.string.library_memory_tainted, taintSources(resources, p.taintedBy)),
                    style = LocusType.supporting,
                    color = Locus.colors.onCautionContainer,
                )
                entry.projectName?.let { SupportingText(stringResource(R.string.library_lessons_project, it)) }
                if (p.replaces) SupportingText(stringResource(R.string.library_lessons_replaces))
                entry.chat?.let { chat ->
                    Text(
                        stringResource(R.string.library_memory_from_chat, shownChatTitle(chat.title)),
                        Modifier.clickable(onClickLabel = stringResource(R.string.library_memory_open_chat)) { actions.openChat(chat.id) }
                            .heightIn(min = Sizes.touchTarget).wrapContentHeight(Alignment.CenterVertically),
                        style = LocusType.supporting,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
                CodeSurface(Modifier.fillMaxWidth()) {
                    SelectionContainer { Text(p.content, Modifier.padding(Spacing.sm), style = LocusType.rowSupporting) }
                }
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.End), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    TextButton(onClick = { actions.dismissLesson(p.id) }) { Text(stringResource(R.string.library_lessons_dismiss)) }
                    TextButton(onClick = { actions.keepLesson(p.id) }) { Text(stringResource(R.string.library_lessons_keep)) }
                }
            }
        }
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
        OutlinedTextField(
            text, { text = it.replace('\n', ' ') },
            label = { Text(stringResource(R.string.library_about_line_label)) },
            singleLine = true,
            isError = refusal != null || text.length > LearnedProfile.MAX_LINE,
            supportingText = { Text(refusal ?: stringResource(R.string.library_about_line_count, text.length, LearnedProfile.MAX_LINE)) },
            modifier = Modifier.fillMaxWidth(),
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
