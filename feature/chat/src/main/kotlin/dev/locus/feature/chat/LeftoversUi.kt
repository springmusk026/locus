package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.repository.ChatLeftovers
import dev.locus.core.data.repository.Leftover
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SheetPages
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusPill
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.directionShown
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import dev.locus.core.designsystem.R as DesignR

// "What this chat left behind" in a chat's menu (docs/design/leftovers.md).

/** The sheet: [items] null while they're read, and the one being removed, if any. */
@Immutable
internal data class LeftoversState(
    val items: List<Leftover>? = null,
    val failed: Boolean = false,
    val removing: Leftover? = null,
    val busy: Boolean = false,
    val removeFailed: Boolean = false,
)

/** What the sheet can do. */
internal class LeftoversActions(
    val ask: (Leftover) -> Unit = {},
    val keep: () -> Unit = {},
    val remove: () -> Unit = {},
    val retry: () -> Unit = {},
    val close: () -> Unit = {},
)

@HiltViewModel
class LeftoversViewModel @Inject constructor(private val leftovers: ChatLeftovers) : ViewModel() {
    private val _state = MutableStateFlow<LeftoversState?>(null)
    private var chatId = ""

    /** Null while the sheet is closed. */
    internal val state: StateFlow<LeftoversState?> = _state

    internal val actions = LeftoversActions(
        ask = { item -> _state.update { it?.copy(removing = item, removeFailed = false) } },
        keep = { _state.update { it?.copy(removing = null) } },
        remove = ::remove,
        retry = { open(chatId) },
        close = { _state.value = null },
    )

    fun open(conversationId: String) {
        chatId = conversationId
        _state.value = LeftoversState()
        viewModelScope.launch { read() }
    }

    private suspend fun read() {
        val found = runCatchingCancellable { leftovers.of(chatId) }
        _state.update { it?.copy(items = found.getOrNull(), failed = found.isFailure, removing = null, busy = false) }
    }

    private fun remove() {
        val item = _state.value?.removing ?: return
        _state.update { it?.copy(busy = true, removeFailed = false) }
        viewModelScope.launch {
            // Gone already is as good as removed: the list read again says what is left.
            runCatchingCancellable { leftovers.remove(chatId, item) }
                .onSuccess { read() }
                .onFailure { _state.update { it?.copy(busy = false, removeFailed = true) } }
        }
    }
}

/** The chat menu's entry that opens the sheet ([LeftoversHost]). */
@Composable
internal fun rememberLeftoversItem(chatId: String, viewModel: LeftoversViewModel = hiltViewModel()) =
    ChatMenuItem(stringResource(R.string.chat_left_title), LocusIcons.Layers) { viewModel.open(chatId) }

@Composable
internal fun LeftoversHost(viewModel: LeftoversViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // The list and the question are two pages of one sheet.
    SheetPages(state, page = { it.removing != null }) { LeftoversSheet(it, viewModel.actions) }
}

/** The list, or the question before one is removed: one sheet at a time. */
@Composable
internal fun LeftoversSheet(state: LeftoversState, actions: LeftoversActions) {
    val removing = state.removing
    if (removing != null) {
        RemoveLeftoverSheet(removing, state, actions)
        return
    }
    LocusSheet(title = stringResource(R.string.chat_left_title), subtitle = stringResource(R.string.chat_left_subtitle), onDismiss = actions.close) {
        val items = state.items
        when {
            state.failed -> JoinedList {
                piece {
                    ListRow(stringResource(R.string.chat_left_failed), titleMaxLines = 3, trailing = {
                        TextButton(onClick = actions.retry) { Text(stringResource(DesignR.string.common_retry)) }
                    })
                }
            }
            items == null -> SectionNote(stringResource(R.string.chat_left_loading))
            items.isEmpty() -> SectionNote(stringResource(R.string.chat_left_empty))
            else -> JoinedList { items.forEach { item -> piece { LeftoverRow(item, onRemove = { actions.ask(item) }) } } }
        }
    }
}

@Composable
private fun LeftoverRow(item: Leftover, onRemove: () -> Unit) {
    val words = words(item.kind)
    val name = directionShown(item.name)
    val detail = item.detail.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.let(::directionShown)
    ListRow(
        title = name,
        titleMaxLines = 2,
        subtitle = listOfNotNull(stringResource(words.label), detail).joinToString("\n"),
        subtitleMaxLines = SUBTITLE_LINES,
        leading = { IconTile(words.icon) },
        meta = if (item.readOutside || item.waiting) ({ LeftoverNotes(item) }) else null,
        trailing = { IconButton(onClick = onRemove) { Icon(words.button, contentDescription = stringResource(words.title, name)) } },
    )
}

/** What to know before keeping it, never cut short. */
@Composable
private fun LeftoverNotes(item: Leftover) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        if (item.readOutside) SupportingText(stringResource(R.string.chat_left_outside))
        if (item.waiting) StatusPill(stringResource(R.string.chat_left_waiting), Tone.Caution)
    }
}

@Composable
private fun RemoveLeftoverSheet(item: Leftover, state: LeftoversState, actions: LeftoversActions) {
    val words = words(item.kind)
    ConfirmSheet(
        title = stringResource(words.title, directionShown(item.name)),
        message = stringResource(words.body),
        confirmLabel = stringResource(words.action),
        tone = Tone.Critical,
        busy = state.busy,
        error = if (state.removeFailed) stringResource(R.string.chat_left_remove_failed) else null,
        onConfirm = actions.remove,
        onDismiss = actions.keep,
    )
}

/** A kind's name and icon, as in Library and Tasks, and what its button says and does. */
private class KindWords(val label: Int, val icon: ImageVector, val body: Int, stop: Boolean = false) {
    val action = if (stop) R.string.chat_left_stop else DesignR.string.common_remove
    val title = if (stop) R.string.chat_left_stop_title else R.string.chat_left_remove_title
    val button = if (stop) LocusIcons.Stop else LocusIcons.Trash
}

private fun words(kind: Leftover.Kind): KindWords = when (kind) {
    Leftover.Kind.NOTE -> KindWords(R.string.chat_left_note, LocusIcons.Note, R.string.chat_left_remove_note)
    Leftover.Kind.ABOUT_YOU -> KindWords(R.string.chat_left_about_you, LocusIcons.Note, R.string.chat_left_remove_line)
    Leftover.Kind.LESSON -> KindWords(R.string.chat_left_lesson, LocusIcons.Note, R.string.chat_left_remove_line)
    Leftover.Kind.TASK -> KindWords(R.string.chat_left_task, LocusIcons.Clock, R.string.chat_left_remove_task)
    Leftover.Kind.FOLLOW_UP -> KindWords(R.string.chat_follow_up_kind_unknown, LocusIcons.Clock, R.string.chat_follow_up_cancelled_note)
    Leftover.Kind.SKILL -> KindWords(R.string.chat_left_skill, LocusIcons.Library, R.string.chat_left_remove_files)
    Leftover.Kind.CONNECTOR -> KindWords(R.string.chat_left_connector, LocusIcons.Plug, R.string.chat_left_remove_connector)
    Leftover.Kind.HELPER -> KindWords(R.string.chat_left_helper, LocusIcons.Sparkle, R.string.chat_left_remove_files)
    Leftover.Kind.SERVICE -> KindWords(R.string.chat_left_service, LocusIcons.Terminal, R.string.chat_left_stop_body, stop = true)
}

/** The kind, and two lines of what it says. */
private const val SUBTITLE_LINES = 3
