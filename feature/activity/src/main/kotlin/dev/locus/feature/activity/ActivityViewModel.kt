package dev.locus.feature.activity

import dev.locus.core.designsystem.chatTitleText
import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.repository.ActivityRepository
import dev.locus.core.data.repository.AuditCounts
import dev.locus.core.data.repository.AuditQuery
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.designsystem.Accent
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.accentFor
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.TASK_BUDGET_ENTRY
import dev.locus.core.model.toolActivity
import dev.locus.core.model.toolLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import javax.inject.Inject

enum class TimeRange(@StringRes val label: Int) {
    Today(R.string.activity_filters_range_today),
    Week(R.string.activity_filters_range_week),
    All(R.string.activity_filters_range_all),
}

/** The kinds of tool, by their accent, with the names the filter chips use. */
enum class KindFilter(@StringRes val label: Int, val accent: Accent) {
    Files(R.string.activity_filters_kind_files, Accent.Files),
    Web(R.string.activity_filters_kind_web, Accent.Web),
    Linux(R.string.activity_filters_kind_linux, Accent.Linux),
    Memory(R.string.activity_filters_kind_memory, Accent.Memory),
    Phone(R.string.activity_filters_kind_phone, Accent.Device),
    Connectors(R.string.activity_filters_kind_connectors, Accent.Connector),
    Agent(R.string.activity_filters_kind_agent, Accent.Agent),
}

/** Outcomes worth finding. Automatic successes are the norm and have no filter of their own. */
enum class StatusFilter(@StringRes val label: Int) {
    Failed(R.string.activity_filters_status_failed),
    Approved(R.string.activity_filters_status_approved),
    Declined(R.string.activity_filters_status_declined),
    Blocked(R.string.activity_filters_status_blocked),
    Reviewer(R.string.activity_filters_status_reviewer),
}

data class ActivityFilters(
    val query: String = "",
    val kind: KindFilter? = null,
    val status: StatusFilter? = null,
    val range: TimeRange = TimeRange.All,
    /** One task's entries, from its receipt: its chat and helpers, its time span and decisions. */
    val task: dev.locus.core.model.TaskActivityFilter? = null,
) {
    val isDefault: Boolean get() = query.isBlank() && kind == null && status == null && range == TimeRange.All && task == null
}

data class ActivityUiState(
    val loading: Boolean = true,
    val filters: ActivityFilters = ActivityFilters(),
    /** The chat this view is limited to, or null for everything. */
    val conversationId: String? = null,
    val scopeTitle: UiText? = null,
    /** Whether the chat this view is limited to is still known (so it can be opened); false once it's deleted. */
    val scopeChatKnown: Boolean = false,
    /** Whether the scope came from inside this screen ("View all in this chat"), so Back widens it again. */
    val scopedHere: Boolean = false,
    val days: List<DaySection> = emptyList(),
    val hasMore: Boolean = false,
    /** Calls ever recorded in this scope, ignoring filters, to tell "nothing yet" from "no matches". */
    val totalInScope: Int = 0,
    val today: AuditCounts = AuditCounts(0, 0),
    val expanded: Set<String> = emptySet(),
)

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@HiltViewModel
class ActivityViewModel @Inject constructor(
    private val activity: ActivityRepository,
    conversations: ConversationRepository,
    settings: SettingsRepository,
    /** Lock Locus and locked chats; null in tests that don't need it (nothing is locked then). */
    appLock: dev.locus.core.data.lock.AppLock? = null,
) : ViewModel() {

    private val filters = MutableStateFlow(ActivityFilters())
    private val scope = MutableStateFlow<Scope>(Scope(null, here = false))
    private val limit = MutableStateFlow(PAGE)
    private val expanded = MutableStateFlow<Set<String>>(emptySet())
    private var started = false

    private data class Scope(val conversationId: String?, val here: Boolean)

    /** Sets the chat this screen opened on (from the route); later calls are ignored. */
    fun start(conversationId: String?, task: dev.locus.core.model.TaskActivityFilter? = null) {
        if (started) return
        started = true
        scope.value = Scope(task?.conversationId ?: conversationId, here = false)
        if (task != null) filters.update { it.copy(task = task) }
    }

    /** Widens a task receipt's view back to the whole chat. */
    fun clearTask() = changeFilters { it.copy(task = null) }

    fun setQuery(q: String) = changeFilters { it.copy(query = q) }
    fun setKind(k: KindFilter?) = changeFilters { it.copy(kind = k) }
    fun setStatus(s: StatusFilter?) = changeFilters { it.copy(status = s) }
    fun setRange(r: TimeRange) = changeFilters { it.copy(range = r) }
    fun clearFilters() = changeFilters { ActivityFilters() }

    fun toggle(runKey: String) = expanded.update { if (runKey in it) it - runKey else it + runKey }

    fun loadMore() = limit.update { it + PAGE }

    /** "View all in this chat": the same screen, limited to one conversation. */
    fun showChat(conversationId: String) {
        scope.value = Scope(conversationId, here = true)
        limit.value = PAGE
    }

    /** Back from a chat view opened inside this screen. */
    fun showEverything() {
        scope.value = Scope(null, here = false)
        limit.value = PAGE
    }

    private fun changeFilters(f: (ActivityFilters) -> ActivityFilters) {
        filters.update(f)
        limit.value = PAGE
    }

    private val chats: Flow<Map<String, RunChat>> = combine(conversations.allWithHelpers, settings.settings) { list, s ->
        val titles = list.associate { it.id to it.title }
        list.associate { c ->
            val p = s.provider(c.providerId)
            val parent = c.parentConversationId
            c.id to RunChat(
                // A helper's run is named after its job and the chat it worked for.
                title = if (parent == null) chatTitleText(c.title) else helperTitle(c.agentType, titles[parent]),
                exists = parent == null || parent in titles,
                openId = parent ?: c.id,
                provider = p?.let { RunProvider(it.name, it.baseUrl, it.format == ApiFormat.ON_DEVICE, c.modelOverride ?: it.model) },
            )
        }
    }

    /** Locked chats this session hasn't unlocked (docs/design/app-lock.md): their steps aren't listed here. */
    private val hidden: Flow<dev.locus.core.model.AppLockStatus> =
        (appLock?.status ?: kotlinx.coroutines.flow.flowOf(null)).map { it ?: dev.locus.core.model.AppLockStatus() }

    /** Those chats and their helpers by id: not counted either, and never the chat this view is limited to. */
    private val hiddenIds: Flow<Set<String>> = combine(chats, hidden) { c, lock -> hiddenChats(c.mapValues { it.value.openId }, lock) }.distinctUntilChanged()

    /** The chat asked for, or everything while that chat is hidden: a view of it would show its name. */
    private val shownScope: Flow<Scope> = combine(scope, hiddenIds) { s, ids -> if (s.conversationId in ids) Scope(null, here = false) else s }.distinctUntilChanged()

    private val shownFilters: Flow<ActivityFilters> =
        combine(filters, hiddenIds) { f, ids -> if (f.task?.conversationId in ids) f.copy(task = null) else f }.distinctUntilChanged()

    /**
     * Whether back widens a chat's view opened inside this screen, from the moment it's asked for:
     * [ActivityUiState.scopedHere] waits for that chat's entries, so right after "View all in this chat"
     * back would otherwise leave the screen.
     */
    val backToEverything: StateFlow<Boolean> = shownScope.map { it.here }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // Typing shouldn't requery on every keystroke; chips and range apply at once.
    private val debouncedFilters: Flow<ActivityFilters> = shownFilters
        .debounce { if (it.query.isNotBlank()) 250L else 0L }
        .distinctUntilChanged()

    private val window: Flow<Window> = combine(debouncedFilters, shownScope, limit, activity.observeToolNames()) { f, s, lim, names ->
        WindowQuery(query(f, s.conversationId, names), lim, f, s)
    }.distinctUntilChanged().flatMapLatest { w ->
        // One extra row tells whether there's more to load.
        activity.observe(w.query, w.limit + 1).map { Window(it.take(w.limit), it.size > w.limit, w.filters, w.scope) }
    }

    private data class WindowQuery(val query: AuditQuery, val limit: Int, val filters: ActivityFilters, val scope: Scope)

    /** One scope's entries; [scope] goes with them, so the screen changes scope only once they're read. */
    private data class Window(val entries: List<dev.locus.core.model.AuditEntry>, val hasMore: Boolean, val filters: ActivityFilters, val scope: Scope)

    private data class Counts(val scope: Scope, val total: Int, val today: AuditCounts)

    private val counts: Flow<Counts> = combine(shownScope, hiddenIds, ::Pair).flatMapLatest { (s, ids) ->
        combine(shownCounts(0L, s, ids), shownCounts(startOfDay(0), s, ids)) { all, today -> Counts(s, all.total, today) }
    }

    /** What [scope] did since [since], without the [hidden] chats' part: a number would tell what one is up to. */
    private fun shownCounts(since: Long, scope: Scope, hidden: Set<String>): Flow<AuditCounts> {
        val all = activity.observeCounts(since, scope.conversationId)
        if (scope.conversationId != null || hidden.isEmpty()) return all
        return combine(all, combine(hidden.map { activity.observeCounts(since, it) }) { it.toList() }) { counts, left ->
            AuditCounts((counts.total - left.sumOf { it.total }).coerceAtLeast(0), (counts.failed - left.sumOf { it.failed }).coerceAtLeast(0))
        }
    }

    private val sections: Flow<Pair<Window, List<DaySection>>> = combine(window, chats, hidden) { w, c, lock ->
        val shown = visibleEntries(w.entries, lock) { id -> c[id]?.openId }
        val runs = clusterRuns(shown, { id -> c[id] ?: RunChat(UiText.Res(R.string.activity_deleted_chat), exists = false) })
        w to runs.groupBy { dayLabel(it.latest.startedAt) }.map { (day, list) -> DaySection(day, list) }
    }.flowOn(Dispatchers.Default)

    // The scope comes with its entries and counts: a scope just changed waits for both, so its page never
    // shows the scope before it (docs/design/design-system.md, "Page motion").
    val uiState: StateFlow<ActivityUiState> = combine(sections, counts, expanded, chats) { (w, days), counts, open, c ->
        val s = w.scope
        if (counts.scope != s) return@combine null
        ActivityUiState(
            loading = false,
            conversationId = s.conversationId,
            scopeTitle = s.conversationId?.let { c[it]?.title ?: UiText.Res(R.string.activity_deleted_chat) },
            scopeChatKnown = s.conversationId?.let { it in c } == true,
            scopedHere = s.here,
            days = days,
            hasMore = w.hasMore,
            totalInScope = counts.total,
            today = counts.today,
            expanded = open,
        )
    }.filterNotNull().combine(shownFilters) { state, f -> state.copy(filters = f) } // the search field follows typing at once
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ActivityUiState())

    private companion object {
        const val PAGE = 300

        fun startOfDay(daysAgo: Int): Long = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, -daysAgo)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        fun query(f: ActivityFilters, conversationId: String?, toolNames: List<String>): AuditQuery {
            val text = f.query.trim().takeIf { it.isNotEmpty() }
            val task = f.task
            if (task != null) {
                // A task receipt's view: its chat and helpers in its time span, with the decisions it counted.
                return AuditQuery(
                    since = task.since,
                    until = task.until,
                    conversationId = conversationId ?: task.conversationId,
                    withHelpers = true,
                    decisions = task.decisions.ifEmpty { null },
                    text = text,
                    textTools = text?.let { t -> toolNames.filter { it.contains(t, ignoreCase = true) || toolActivity(it).contains(t, ignoreCase = true) }.toSet() }.orEmpty(),
                )
            }
            val (decisions, onlyErrors) = when (f.status) {
                null -> null to false
                StatusFilter.Failed -> setOf(ApprovalDecision.AUTO_ALLOWED, ApprovalDecision.USER_APPROVED, ApprovalDecision.REVIEWER_ALLOWED, ApprovalDecision.REMEMBERED_ALLOWED, ApprovalDecision.INVALID_INPUT) to true
                StatusFilter.Approved -> setOf(ApprovalDecision.USER_APPROVED) to false
                StatusFilter.Declined -> setOf(ApprovalDecision.USER_DENIED) to false
                StatusFilter.Blocked -> setOf(ApprovalDecision.POLICY_DENIED) to false
                StatusFilter.Reviewer -> setOf(ApprovalDecision.REVIEWER_ALLOWED, ApprovalDecision.REVIEWER_DENIED) to false
            }
            return AuditQuery(
                since = when (f.range) {
                    TimeRange.Today -> startOfDay(0)
                    TimeRange.Week -> startOfDay(6)
                    TimeRange.All -> 0L
                },
                conversationId = conversationId,
                // A task's budget entries aren't tool calls of any kind.
                tools = f.kind?.let { k -> toolNames.filter { it != TASK_BUDGET_ENTRY && accentFor(it).first == k.accent }.toSet() },
                decisions = decisions,
                onlyErrors = onlyErrors,
                text = text,
                // Labels are worked out in Kotlin, so match them here: "searched" finds web_search.
                textTools = text?.let { t ->
                    toolNames.filter { n ->
                        n.contains(t, ignoreCase = true) ||
                            toolActivity(n).contains(t, ignoreCase = true) ||
                            toolLabel(n, "{}", done = true).contains(t, ignoreCase = true)
                    }.toSet()
                }.orEmpty(),
            )
        }

        fun dayLabel(millis: Long): UiText = when {
            DateUtils.isToday(millis) -> UiText.Res(R.string.activity_day_today)
            DateUtils.isToday(millis + DateUtils.DAY_IN_MILLIS) -> UiText.Res(R.string.activity_day_yesterday)
            else -> UiText.Plain(DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(millis)))
        }
    }
}

/**
 * A helper's run, named after its job and the chat it worked for: "Research helper · Trip plans". The job
 * is the helper's type as saved (an id, not translated); a helper saved without one is just "Helper".
 */
internal fun helperTitle(agentType: String?, parentTitle: String?): UiText {
    val parent = parentTitle?.let(UiText::Plain) ?: UiText.Res(R.string.activity_deleted_chat)
    return if (agentType == null) UiText.Res(R.string.activity_helper_chat_untyped, parent)
    else UiText.Res(R.string.activity_helper_chat, agentType.replaceFirstChar { it.uppercase() }, parent)
}

/**
 * [entries] without those of a locked chat this session hasn't unlocked, its helpers' included
 * ([openIdOf] names the chat a helper worked for). Pure.
 */
internal fun visibleEntries(
    entries: List<dev.locus.core.model.AuditEntry>,
    lock: dev.locus.core.model.AppLockStatus,
    openIdOf: (String) -> String?,
): List<dev.locus.core.model.AuditEntry> =
    if (lock.settings.lockedChats.isEmpty()) entries else entries.filterNot { e -> lock.redactInApp(e.conversationId) || lock.redactInApp(openIdOf(e.conversationId)) }

/** The ids of the locked chats this session hasn't unlocked and of their helpers ([openIds]: each chat's own id, or its parent's). Pure. */
internal fun hiddenChats(openIds: Map<String, String?>, lock: dev.locus.core.model.AppLockStatus): Set<String> {
    if (lock.settings.lockedChats.isEmpty()) return emptySet()
    val helpers = openIds.filter { (id, openId) -> lock.redactInApp(id) || lock.redactInApp(openId) }.keys
    return helpers + lock.settings.lockedChats.filter { lock.redactInApp(it) }
}
