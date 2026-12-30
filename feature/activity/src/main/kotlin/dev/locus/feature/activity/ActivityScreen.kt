package dev.locus.feature.activity

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.PredictivePages
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.joinedItems
import dev.locus.core.designsystem.rememberPredictivePages
import dev.locus.core.designsystem.screenContentPadding
import dev.locus.core.model.AuditEntry

/**
 * Everything the agent did, grouped into runs (bursts of work in one chat) under day headers, with
 * search and filters. [conversationId] limits it to one chat, e.g. when opened from that chat.
 */
@Composable
fun ActivityRoute(
    onBack: () -> Unit,
    onOpenConversation: (String) -> Unit = {},
    conversationId: String? = null,
    /** Opened from a task receipt: just that task's matching entries, until the user widens it. */
    task: dev.locus.core.model.TaskActivityFilter? = null,
    viewModel: ActivityViewModel = hiltViewModel(),
) {
    remember(viewModel) { viewModel.start(conversationId, task); true }
    val live by viewModel.uiState.collectAsStateWithLifecycle()
    var detail by remember { mutableStateOf<Pair<AuditEntry, Run>?>(null) }
    // Runs whose whole timeline is showing, past the first [RUN_PREVIEW] calls.
    var fullRuns by remember { mutableStateOf(emptySet<String>()) }
    // A chat's view opened here ("View all in this chat") is a page over everything: the back gesture peeks
    // at everything as it was and widens it on release (docs/design/design-system.md, "Page motion"). Back
    // is the screen's from the moment the chat's view is asked for; the page moves once its entries arrive.
    val backHere by viewModel.backToEverything.collectAsStateWithLifecycle()
    val page = ActivityPage.of(live)
    val previous = ActivityPage.Everything.takeIf { backHere && page != it }
    val pages = rememberPredictivePages(page, previous, enabled = backHere) { viewModel.showEverything() }

    val filterActions = FilterActions(viewModel::setQuery, viewModel::setStatus, viewModel::setKind, viewModel::setRange, viewModel::clearTask)
    val rows = RunActions(
        toggle = { viewModel.toggle(it.key) },
        showAll = { fullRuns = fullRuns + it.key },
        open = { run, entry -> detail = entry to run },
        viewChat = { viewModel.showChat(it.conversationId) },
        openChat = { onOpenConversation(it.chat.openId ?: it.conversationId) },
    )

    val title = live.scopeTitle?.asString() ?: stringResource(R.string.activity_screen_title)
    LocusScreen(
        title,
        // A chat's view is named once the chat is known.
        opensAs = if (live.loading && (conversationId != null || task != null)) "" else title,
        // A chat's name is a thing the user opened, not a page of the app.
        largeTitle = live.conversationId == null,
        onBack = if (backHere) viewModel::showEverything else onBack,
        status = { TopStatus(live) },
        actions = {
            val id = live.conversationId
            val exists = live.days.firstOrNull()?.runs?.firstOrNull()?.chat?.exists ?: live.scopeChatKnown
            if (id != null && exists) {
                IconButton(onClick = { onOpenConversation(id) }) { Icon(LocusIcons.Chats, contentDescription = stringResource(R.string.activity_top_open_chat)) }
            }
        },
    ) { padding ->
        PredictivePages(pages, page, live, depth = { it.depth }, previous = previous) { _, state ->
            if (state == null || state.loading) {
                LoadingState(Modifier.padding(padding))
                return@PredictivePages
            }
            if (state.totalInScope == 0 && state.filters.isDefault) {
                EmptyState(
                    stringResource(if (state.conversationId == null) R.string.activity_empty_nothing_title else R.string.activity_empty_chat_title),
                    stringResource(R.string.activity_empty_message),
                    Modifier.padding(padding),
                    icon = LocusIcons.Activity,
                )
                return@PredictivePages
            }
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = screenContentPadding(padding),
            ) {
                item(key = "filters", contentType = "filters") {
                    FilterBar(state.filters, inChat = state.conversationId != null, filterActions)
                }
                if (state.days.isEmpty()) {
                    item(key = "none", contentType = "none") { NoResults(state.filters, viewModel::clearFilters) }
                }
                state.days.forEach { day ->
                    item(key = "day:${day.label}", contentType = "day") { SectionLabel(day.label.asString(), large = true) }
                    joinedItems(dayRows(day.runs, state.expanded, fullRuns), key = { it.key }) { DayRowContent(it, inChat = state.conversationId != null, rows) }
                }
                if (state.hasMore) {
                    item(key = "more", contentType = "more") {
                        MainButton(stringResource(R.string.activity_list_load_older), viewModel::loadMore, Modifier.fillMaxWidth().padding(top = Spacing.lg), tonal = true)
                    }
                }
            }
        }
    }

    SheetFor(detail) { (entry, run) ->
        DetailSheet(
            entry,
            run.chat,
            onDismiss = { detail = null },
            onOpenChat = if (run.chat.exists) ({ detail = null; onOpenConversation(run.chat.openId ?: run.conversationId) }) else null,
        )
    }
}

@Composable
private fun TopStatus(state: ActivityUiState) {
    if (state.conversationId != null) {
        if (state.totalInScope > 0) {
            StatusLine(pluralStringResource(R.plurals.activity_top_status_chat, state.totalInScope, state.totalInScope), Tone.Neutral)
        }
        return
    }
    val today = state.today
    if (today.total == 0) return
    // A failed call is routine for an agent (a file that wasn't there yet), so the words say it; the runs below mark them.
    StatusLine(
        if (today.failed > 0) {
            pluralStringResource(R.plurals.activity_top_status_today_failed, today.total, today.total, today.failed)
        } else {
            pluralStringResource(R.plurals.activity_top_status_today, today.total, today.total)
        },
        Tone.Neutral,
    )
}
