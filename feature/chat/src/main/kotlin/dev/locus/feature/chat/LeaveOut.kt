package dev.locus.feature.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.isLargeFont
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.model.LeftOutMessages
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

// Leaving a message, a reply or a step's result out of what the model gets (docs/design/leave-out.md).

@HiltViewModel
class LeaveOutViewModel @Inject constructor(
    private val settings: SettingsRepository,
    private val conversations: ConversationRepository,
) : ViewModel() {
    fun leftOut(conversationId: String): Flow<Set<String>> =
        settings.settings.map { it.leftOut[conversationId]?.ids.orEmpty() }.distinctUntilChanged()

    /** Leaves [key] out from the next message on, or includes it again. */
    fun set(conversationId: String, key: String, out: Boolean) {
        viewModelScope.launch {
            val last = conversations.history(conversationId).lastOrNull() ?: return@launch
            settings.setLeftOut(conversationId, key, out, last.createdAt)
            conversations.forgetOnDeviceState(conversationId)
        }
    }
}

/** What one message, reply or result can do here: [unavailable] says why it can't be changed, as in [HistoryMenuItems]. */
internal data class LeaveOutItem(val leftOut: Boolean, val running: Boolean, val unavailable: SummariseUnavailable?, val set: (Boolean) -> Unit) {
    val offered: Boolean get() = !running && unavailable == null

    /** What a menu's entry for it says. */
    val label: Int get() = if (leftOut) R.string.chat_leave_out_include else R.string.chat_leave_out_add
}

/** What an open chat leaves out. Each row asks for its own [item], so a change recomposes only the rows it's about. */
@Stable
internal class LeaveOut(
    private val keys: State<Set<String>>,
    private val actions: State<Map<String, MessageActions>>,
    private val running: State<Boolean>,
    private val set: (key: String, out: Boolean) -> Unit,
) {
    fun isOut(key: String): Boolean = key in keys.value

    @Composable
    fun item(key: String): LeaveOutItem {
        val out by remember(this, key) { derivedStateOf { isOut(key) } }
        val unavailable by remember(this, key) { derivedStateOf { actions.value[LeftOutMessages.messageOf(key)]?.leaveOut } }
        val busy by running
        return remember(this, key, out, busy, unavailable) { LeaveOutItem(out, busy, unavailable) { set(key, it) } }
    }
}

/** Null where nothing can be left out: an imported chat, a coding agent's. */
@Suppress("CompositionLocalAllowlist") // Set once by ChatRoute, read by the rows; a parameter would cross every kind of row and step.
internal val LocalLeaveOut = compositionLocalOf<LeaveOut?> { null }

/** The open chat's [LeaveOut], saying in a short message what a change means; null for an imported chat. */
@Composable
internal fun rememberLeaveOut(chatId: String, state: ChatUiState, viewModel: LeaveOutViewModel = hiltViewModel()): LeaveOut? {
    val keys = remember(viewModel, chatId) { viewModel.leftOut(chatId) }.collectAsState(emptySet())
    val actions = rememberUpdatedState(state.messageActions)
    // A parked step's run goes on from the middle of a turn, so nothing changes under it either.
    val running = rememberUpdatedState(state.run.running || state.run.parked != null)
    val feedback = Locus.feedback
    val left = stringResource(R.string.chat_leave_out_done)
    val included = stringResource(R.string.chat_leave_out_undone)
    val set: (String, Boolean) -> Unit = remember(viewModel, chatId, feedback, left, included) {
        { key, out ->
            viewModel.set(chatId, key, out)
            feedback.show(if (out) left else included)
        }
    }
    return remember(keys, set) { LeaveOut(keys, actions, running, set) }.takeIf { state.importedFrom == null }
}

/** [content], faded while [item] is left out, with the line that says so and brings it back. [end]: on the user's side. */
@Composable
internal fun LeaveOutFrame(item: LeaveOutItem?, end: Boolean = false, content: @Composable () -> Unit) {
    val out = item?.takeIf { it.leftOut }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (end) Alignment.End else Alignment.Start) {
        Box(if (out != null) Modifier.alpha(Emphasis.muted) else Modifier) { content() }
        if (out != null) LeftOutLine(out)
    }
}

/** "Left out of the context", with Include again where that's possible now. */
@Composable
internal fun LeftOutLine(item: LeaveOutItem, modifier: Modifier = Modifier) {
    val again: @Composable () -> Unit = {
        if (item.offered) TextButton(onClick = { item.set(false) }) { Text(stringResource(R.string.chat_leave_out_include)) }
    }
    if (isLargeFont()) {
        Column(modifier) {
            LeftOutLabel()
            again()
        }
        return
    }
    Row(modifier.heightIn(min = Sizes.touchTarget), verticalAlignment = Alignment.CenterVertically) {
        LeftOutLabel(Modifier.weight(1f, fill = false))
        again()
    }
}

@Composable
private fun LeftOutLabel(modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(
            LocusIcons.EyeOff, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = Spacing.sm).size(IconSize.small),
        )
        SupportingText(stringResource(R.string.chat_leave_out_label), style = LocusType.rowSupporting)
    }
}

/** Under an open step's result: leave it out, or that it is. Nothing while the step has no result to leave out. */
@Composable
internal fun LeaveOutResult(key: String, modifier: Modifier = Modifier) {
    val item = LocalLeaveOut.current?.item(key) ?: return
    when {
        item.leftOut -> LeftOutLine(item, modifier)
        item.offered -> TextButton(onClick = { item.set(true) }, modifier = modifier.offset(x = -Spacing.md)) { Text(stringResource(R.string.chat_leave_out_result)) }
        else -> leaveOutUnavailableText(item)?.let { SupportingText(stringResource(R.string.chat_leave_out_result_off, it), modifier) }
    }
}

@Composable
private fun leaveOutUnavailableText(item: LeaveOutItem): String? = summariseUnavailableText(LocalResources.current, item.running, item.unavailable)

/** " · Left out of the context: 2" after a folded turn's line, so it's told without opening the steps; empty for none. */
@Composable
internal fun leftOutNote(calls: List<ChatItem.ToolCall>): String {
    val leaveOut = LocalLeaveOut.current ?: return ""
    val count by remember(leaveOut, calls) { derivedStateOf { calls.count { leaveOut.isOut(it.key) } } }
    return if (count == 0) "" else " · " + stringResource(R.string.chat_leave_out_count, count)
}
