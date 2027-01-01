package dev.locus.feature.tasks

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import dev.locus.core.designsystem.ProseField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.tasks.RunNowStatus
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.rememberTypedSecret
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusFeedbackHost
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusListScreen
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ProvideLocusFeedback
import dev.locus.core.designsystem.SettingsLink
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.TimeSheet
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.rememberLocusFeedbackState
import dev.locus.core.designsystem.relativeTimeInSentence
import dev.locus.core.designsystem.rememberSteadyListState
import dev.locus.core.designsystem.scheduleLabel
import dev.locus.core.designsystem.scheduleText
import dev.locus.core.designsystem.shortRes
import dev.locus.core.designsystem.windowIsShort
import dev.locus.core.designsystem.ChoiceRow
import dev.locus.core.model.ScheduleIntervals
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.SettingsDestination
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.TaskRunOutcome
import kotlinx.coroutines.launch

@Composable
fun TasksRoute(onBack: () -> Unit, onOpenChat: (String) -> Unit, viewModel: TasksViewModel = hiltViewModel()) {
    // Tasks hosts its own messages (over the app root's), so they sit above its bottom bar.
    val feedbackState = rememberLocusFeedbackState()
    ProvideLocusFeedback(feedbackState) {
        TasksScreen(onBack, onOpenChat, viewModel, snackbarHost = { LocusFeedbackHost(feedbackState) })
    }
}

/**
 * What sheet is open over the list. It names tasks by id, so it can be saved ([SheetTargetSaver]) and
 * the open sheet, with what was typed, comes back after a rotation.
 */
internal sealed interface SheetTarget {
    data class New(val draft: TaskDraft? = null) : SheetTarget
    data class Edit(val taskId: String, val title: String, val draft: TaskDraft) : SheetTarget
    data class Test(val taskId: String) : SheetTarget
    data class History(val taskId: String) : SheetTarget
    data class Delete(val taskId: String) : SheetTarget

    /** A reminder still to come: when it's due and how it repeats ([ReminderSheet]). */
    data class Reminder(val id: String) : SheetTarget

    /** Delete a repeating reminder: every time to come goes, so it asks first. */
    data class DeleteSeries(val id: String) : SheetTarget
}

internal val SheetTargetSaver = listSaver<SheetTarget?, Any>(
    save = { t ->
        when (t) {
            null -> emptyList()
            is SheetTarget.New -> listOf("new") + t.draft?.let(TaskDraftState::toList).orEmpty()
            is SheetTarget.Edit -> listOf("edit", t.taskId, t.title) + TaskDraftState.toList(t.draft)
            is SheetTarget.Test -> listOf("test", t.taskId)
            is SheetTarget.History -> listOf("history", t.taskId)
            is SheetTarget.Delete -> listOf("delete", t.taskId)
            is SheetTarget.Reminder -> listOf("reminder", t.id)
            is SheetTarget.DeleteSeries -> listOf("delete-series", t.id)
        }
    },
    restore = { v ->
        when (v.firstOrNull()) {
            "new" -> SheetTarget.New(v.drop(1).takeIf { it.size == TaskDraftState.SIZE }?.let(TaskDraftState::fromList))
            "edit" -> SheetTarget.Edit(v[1] as String, v[2] as String, TaskDraftState.fromList(v.drop(3)))
            "test" -> SheetTarget.Test(v[1] as String)
            "history" -> SheetTarget.History(v[1] as String)
            "delete" -> SheetTarget.Delete(v[1] as String)
            "reminder" -> SheetTarget.Reminder(v[1] as String)
            "delete-series" -> SheetTarget.DeleteSeries(v[1] as String)
            else -> null
        }
    },
)

/**
 * Calendar access as the screen asks for it: only when a calendar trigger or the digest needs it, once
 * through Android's prompt, then through the app's settings when Android said no.
 */
internal class CalendarAccess(val denied: Boolean, val request: () -> Unit)

@Composable
private fun rememberCalendarAccess(viewModel: TasksViewModel, onGranted: () -> Unit = {}): CalendarAccess {
    var denied by rememberSaveable { mutableStateOf(false) }
    val granted by rememberUpdatedState(onGranted)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        denied = !ok
        viewModel.refreshSetup()
        if (ok) granted()
    }
    return CalendarAccess(denied) { launcher.launch(Manifest.permission.READ_CALENDAR) }
}

@Composable
private fun TasksScreen(onBack: () -> Unit, onOpenChat: (String) -> Unit, viewModel: TasksViewModel, snackbarHost: @Composable () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // Saved (with the draft it holds), so a half-written task survives a rotation or a theme change.
    var sheet by rememberSaveable(stateSaver = SheetTargetSaver) { mutableStateOf<SheetTarget?>(null) }
    val feedback = Locus.feedback
    val openChat by rememberUpdatedState(onOpenChat)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val resources = LocalResources.current
    val openChatLabel by rememberUpdatedState(stringResource(R.string.tasks_feedback_open_chat))
    // A task filled in from a chat (Repeat as a task, a task_draft card's Review): opens a new task's sheet on it, once.
    var origin by rememberSaveable(stateSaver = TaskOriginSaver) { mutableStateOf<dev.locus.core.data.tasks.TaskOrigin?>(null) }
    TakeChatPrefill(defaults = viewModel::loadedDefaultConditions) { p, conditions ->
        sheet = SheetTarget.New(TaskDraft.prefilled(p, conditions))
        origin = p.origin
        viewModel.clearSaveProblem()
    }
    LaunchedEffect(viewModel) {
        viewModel.eventFlow.collect { event ->
            when (event) {
                is TaskEvent.RunFinished -> {
                    val message = runFinishedMessage(event)
                    val chat = event.chatId?.takeIf { event.status != RunNowStatus.SKIPPED }
                    feedback.show(message.first.asString(resources), message.second, action = chat?.let { openChatLabel }, onAction = chat?.let { { openChat(it) } })
                }
                is TaskEvent.TestSent -> testSentMessage(event).let { (text, tone) -> feedback.show(text.asString(resources), tone) }
                is TaskEvent.DeliveryRetried -> deliveryRetryMessage(event).let { (text, tone) -> feedback.show(text.asString(resources), tone) }
                TaskEvent.Saved -> { sheet = null; origin = null }
                is TaskEvent.Failed -> feedback.show(event.message.asString(resources), Tone.Critical)
                is TaskEvent.ReminderSkipped -> feedback.show(reminderSkippedMessage(resources, event.next, java.time.ZoneId.systemDefault()), Tone.Neutral)
                is TaskEvent.ReminderCancelled -> feedback.show(
                    resources.getString(R.string.tasks_reminders_cancelled, event.reminder.text),
                    Tone.Neutral,
                    action = resources.getString(dev.locus.core.designsystem.R.string.common_undo),
                    onAction = { viewModel.restoreReminder(event.reminder) },
                )
                is TaskEvent.FollowUpCancelled -> feedback.show(
                    resources.getString(R.string.tasks_follow_ups_cancelled),
                    Tone.Neutral,
                    action = resources.getString(dev.locus.core.designsystem.R.string.common_undo),
                    onAction = { viewModel.restoreFollowUp(event.id) },
                )
            }
        }
    }
    // The open editor's task, so its sheet shows that task's retirement warning; kept across a rotation with the sheet.
    val editingId = (sheet as? SheetTarget.Edit)?.taskId
    LaunchedEffect(editingId) { viewModel.editing(editingId) }
    val edit: (ScheduledTask) -> Unit = { task -> scope.launch { sheet = SheetTarget.Edit(task.id, task.title, viewModel.draftOf(task)) } }
    // A new task's sheet, filled in: nothing exists until it's saved.
    val duplicate: (ScheduledTask) -> Unit = { task ->
        val title = resources.getString(R.string.tasks_copy_title, task.title)
        scope.launch { sheet = SheetTarget.New(viewModel.duplicateOf(task, title)) }
    }
    val reminders by viewModel.reminders.collectAsStateWithLifecycle()
    val followUps by viewModel.followUps.collectAsStateWithLifecycle()
    val due = reminders.filter { it.upcoming }.map { it.at } + followUps.map { it.followUp.at }
    val tasks = (state as? TasksUiState.Ready)?.tasks
    // The opened tasks, kept through a rotation and a change of group; a deleted one is forgotten.
    var open by rememberSaveable { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(tasks) { tasks?.let { now -> open = open.filter { id -> now.any { it.task.id == id } } } }
    val clock = rememberRunClock(shown = state to due, millis = { viewModel.clock() }) { now -> SpokenTimes.of(tasks.orEmpty(), due, open, now) }
    val list = TaskListActions(
        clock = clock,
        open = open,
        onToggle = { open = if (it.id in open) open - it.id else open + it.id },
        onOpenChat = onOpenChat,
        onHistory = { sheet = SheetTarget.History(it.id) },
        onTest = { sheet = SheetTarget.Test(it.id) },
        onRunNow = { viewModel.runNow(it.id) },
        onCheckNow = { viewModel.checkNow(it.id) },
        onEdit = edit,
        onDuplicate = duplicate,
        onDelete = { sheet = SheetTarget.Delete(it.id) },
        onRetryDelivery = { viewModel.retryDelivery(it.id) },
        onEnabled = { task, on -> viewModel.setEnabled(task.id, on) },
        onSwitchModel = { viewModel.switchRetiredModel(it.id) },
        calendarAccess = { task -> rememberCalendarAccess(viewModel) { viewModel.checkNow(task.id) } },
    )
    val newTask = { sheet = SheetTarget.New() }
    // The digests' names, in the app's language: a new task's title the user can change.
    val morningTitle = stringResource(R.string.tasks_list_morning_title)
    val newsTitle = stringResource(R.string.tasks_list_news_title)
    val shown = state
    val hasList = shown is TasksUiState.Ready && (shown.tasks.isNotEmpty() || reminders.isNotEmpty() || followUps.isNotEmpty())
    // A short window has no room for a dock under the list, so the button is the list's last action there.
    val docked = hasList && !windowIsShort()
    val groups = remember(tasks) { TaskGroups.of(tasks.orEmpty()) }
    LocusListScreen(
        stringResource(R.string.tasks_list_title),
        onBack = onBack,
        listState = rememberSteadyListState(taskKeys(groups, reminders, followUps)),
        snackbarHost = snackbarHost,
        largeTitle = true,
        bottomBar = { if (docked) NewTaskDock(newTask) },
    ) {
        when (shown) {
            TasksUiState.Loading -> item(key = "loading") { LoadingState(Modifier.fillParentMaxSize()) }
            is TasksUiState.Error -> item(key = "error") { TasksError(shown.message.asString(), viewModel::retry) }
            is TasksUiState.Ready -> {
                if (!hasList) item(key = "none") { NoTasks(newTask) }
                taskSections(groups, list) {
                    followUpsSection(followUps, clock, onOpen = { onOpenChat(it.followUp.conversationId) }, onCancel = { viewModel.cancelFollowUp(it.followUp.id) })
                    remindersSection(
                        reminders, clock.now, clock.zone, viewModel.exactReminders(),
                        // A repeating one asks first: every time to come would go.
                        onCancel = { r -> if (r.repeat != null && r.upcoming) sheet = SheetTarget.DeleteSeries(r.id) else viewModel.cancelReminder(r.id) },
                        onOpen = { r -> sheet = SheetTarget.Reminder(r.id) },
                    )
                }
                ideas(
                    onMorningDigest = { sheet = SheetTarget.New(TaskDraft.morningDigest(viewModel.defaultConditions.value, morningTitle)) },
                    onNewsDigest = { sheet = SheetTarget.New(TaskDraft.newsDigest(viewModel.defaultConditions.value, newsTitle)) },
                )
                if (hasList && !docked) item(key = "new") { NewTaskButton(newTask, Modifier.padding(top = Spacing.xl)) }
                listNotes(shown.tasks)
            }
        }
    }
    val taskOf = { id: String -> tasks?.firstOrNull { it.task.id == id }?.task }
    // A task deleted elsewhere, or a reminder that has fired or gone, since its sheet opened closes it.
    val gone = when (val target = sheet) {
        is SheetTarget.Delete -> tasks != null && taskOf(target.taskId) == null
        is SheetTarget.Reminder -> reminders.none { it.id == target.id && it.upcoming }
        is SheetTarget.DeleteSeries -> reminders.none { it.id == target.id }
        else -> false
    }
    if (gone) LaunchedEffect(sheet) { sheet = null }
    val saving by viewModel.saving.collectAsStateWithLifecycle()
    val editedTask by viewModel.editingTask.collectAsStateWithLifecycle()
    SheetFor(sheet?.let { Triple(it, saving, editedTask) }) { (target, saving, editedTask) ->
        when (target) {
            is SheetTarget.New -> {
                val defaults by viewModel.defaultConditions.collectAsStateWithLifecycle()
                TaskSheet(
                    initial = target.draft ?: TaskDraft(conditions = defaults),
                    editing = null,
                    viewModel = viewModel,
                    onDismiss = { sheet = null; origin = null; viewModel.clearSaveProblem() },
                    onSave = { viewModel.create(it, origin) },
                    fromChat = origin,
                    saving = saving,
                )
            }
            is SheetTarget.Edit -> TaskSheet(
                initial = target.draft,
                editing = target.title,
                viewModel = viewModel,
                onDismiss = { sheet = null; viewModel.clearSaveProblem() },
                onSave = { viewModel.update(target.taskId, it) },
                saving = saving,
                editedTask = editedTask,
            )
            is SheetTarget.Test -> SheetFor(taskOf(target.taskId)) { task ->
                TestEventSheet(
                    task,
                    onDismiss = { sheet = null },
                    onSend = { viewModel.sendTestEvent(task.id, task.title, it); sheet = null },
                )
            }
            is SheetTarget.History -> SheetFor(taskOf(target.taskId)) { task ->
                val events by remember(task.id) { viewModel.history(task.id) }.collectAsStateWithLifecycle(initialValue = null)
                HistorySheet(task, events, onDismiss = { sheet = null }, onOpenChat = { sheet = null; onOpenChat(it) })
            }
            is SheetTarget.Delete -> SheetFor(taskOf(target.taskId)) { task ->
                DeleteTaskSheet(task, onConfirm = { viewModel.delete(task.id); sheet = null }, onDismiss = { sheet = null })
            }
            is SheetTarget.Reminder -> SheetFor(reminders.firstOrNull { it.id == target.id && it.upcoming }) { r ->
                ReminderSheet(
                    reminder = r,
                    now = clock.now,
                    zone = clock.zone,
                    onSave = { rule -> viewModel.setReminderRepeat(r.id, rule); sheet = null },
                    onSkip = { viewModel.skipReminder(r.id); sheet = null },
                    onDelete = {
                        if (r.repeat != null) {
                            sheet = SheetTarget.DeleteSeries(r.id)
                        } else {
                            viewModel.cancelReminder(r.id)
                            sheet = null
                        }
                    },
                    onDismiss = { sheet = null },
                )
            }
            is SheetTarget.DeleteSeries -> SheetFor(reminders.firstOrNull { it.id == target.id }) { r ->
                ConfirmSheet(
                    title = stringResource(R.string.tasks_reminder_delete_title, r.text),
                    message = stringResource(R.string.tasks_reminder_delete_body),
                    confirmLabel = stringResource(R.string.tasks_reminder_delete_series),
                    tone = Tone.Critical,
                    onConfirm = { viewModel.cancelReminder(r.id); sheet = null },
                    onDismiss = { sheet = null },
                )
            }
        }
    }
}

@Composable
private fun DeleteTaskSheet(task: ScheduledTask, onConfirm: () -> Unit, onDismiss: () -> Unit) = ConfirmSheet(
    title = stringResource(R.string.tasks_row_delete_title, task.title),
    message = stringResource(if (task.trigger != null) R.string.tasks_row_delete_message_event else R.string.tasks_row_delete_message_schedule),
    confirmLabel = stringResource(R.string.tasks_row_delete_confirm),
    tone = Tone.Critical,
    onConfirm = onConfirm,
    onDismiss = onDismiss,
)

/** "Skipped. Next time: Tue 10 Nov, 09:00", or that the series ended with the one skipped. */
internal fun reminderSkippedMessage(resources: android.content.res.Resources, next: Long?, zone: java.time.ZoneId): String {
    if (next == null) return resources.getString(R.string.tasks_reminder_skipped_ended)
    val locale = resources.configuration.locales[0]
    return resources.getString(R.string.tasks_reminder_skipped, dev.locus.core.designsystem.formatDateTime(next, dev.locus.core.designsystem.DateSkeleton.WEEKDAY_DAY_MONTH_TIME, locale, zone, null))
}

/** The message for a finished Run now, and its tone. */
internal fun runFinishedMessage(event: TaskEvent.RunFinished): Pair<UiText, Tone> = when (event.status) {
    RunNowStatus.DONE -> UiText.Res(R.string.tasks_run_finished_done, event.title) to Tone.Live
    RunNowStatus.SKIPPED -> UiText.Res(R.string.tasks_run_finished_skipped, event.title) to Tone.Caution
    else -> UiText.Res(R.string.tasks_run_finished_failed, event.title) to Tone.Critical
}

/**
 * The line under a scheduled task's name: its schedule ("Daily at 7:00 AM" when it runs at a time of day,
 * [at] formatted) and how its last run went, or that it's paused. [now] words a time inside the sentence
 * ([relativeTimeInSentence]).
 */
internal fun taskStatusLine(task: ScheduledTask, at: String? = null, now: (Long) -> String): UiText {
    if (task.trigger != null) return triggerStatusLine(task, now)
    val schedule = scheduleWords(task, at)
    val at = task.lastRunAt?.let { now(it) }
    return when {
        !task.enabled -> UiText.Res(R.string.tasks_status_paused, schedule)
        task.lastOutcome == TaskRunOutcome.FAILED ->
            if (at != null) UiText.Res(R.string.tasks_status_last_failed_at, schedule, at) else UiText.Res(R.string.tasks_status_last_failed, schedule)
        task.lastOutcome == TaskRunOutcome.STOPPED ->
            if (at != null) UiText.Res(R.string.tasks_status_last_stopped_at, schedule, at) else UiText.Res(R.string.tasks_status_last_stopped, schedule)
        at != null && task.lastNoNews -> UiText.Res(R.string.tasks_status_no_news, schedule, at)
        at != null -> UiText.Res(R.string.tasks_status_ran, schedule, at)
        else -> UiText.Res(R.string.tasks_status_not_run, schedule)
    }
}

/** What starts [task], in words: "Daily at 7:00 AM" ([at] formatted), "Every 6 hours", or an event task's source. */
internal fun scheduleWords(task: ScheduledTask, at: String? = null): UiText {
    task.trigger?.let { return UiText.Res(it.source.labelRes()) }
    return scheduleText(task.intervalMinutes).let { if (at != null) UiText.Res(R.string.tasks_schedule_at, it, at) else it }
}

/** What a run in progress says on its row. */
internal fun runNowLine(status: RunNowStatus, fromEvent: Boolean = false): UiText = when (status) {
    RunNowStatus.QUEUED -> UiText.Res(if (fromEvent) R.string.tasks_run_line_event_queued else R.string.tasks_run_line_queued)
    RunNowStatus.RUNNING -> UiText.Res(if (fromEvent) R.string.tasks_run_line_event_running else R.string.tasks_run_line_running)
    else -> UiText.Plain("")
}

/** "Last run failed" or "Last run stopped" when the last run didn't finish; null when it did (or hasn't run). */
internal fun lastRunProblem(task: ScheduledTask): UiText? = when (task.lastOutcome) {
    TaskRunOutcome.FAILED -> UiText.Res(R.string.tasks_row_last_run_failed)
    TaskRunOutcome.STOPPED -> UiText.Res(R.string.tasks_row_last_run_stopped)
    TaskRunOutcome.DONE, null -> null
}

/**
 * A task's name, prompt, what starts it (a schedule, or an event with its filter) and conditions: blank
 * for a new task, filled in to edit one ([editing] is its current name), or a template's.
 */
@Composable
internal fun TaskSheet(
    initial: TaskDraft,
    editing: String?,
    viewModel: TasksViewModel,
    onDismiss: () -> Unit,
    onSave: (TaskDraft) -> Unit,
    /** The chat a new task was filled in from (docs/design/scheduled-runs.md, "From a chat"): a note atop the sheet says so. */
    fromChat: dev.locus.core.data.tasks.TaskOrigin? = null,
    /** How the save goes, and the task being edited as its row has it: the host's, which keeps them while the sheet slides away. */
    saving: TaskSaving = viewModel.saving.collectAsStateWithLifecycle().value,
    editedTask: TaskItem? = viewModel.editingTask.collectAsStateWithLifecycle().value,
) {
    var saved by rememberSaveable(initial, stateSaver = TaskDraftSaver) { mutableStateOf(initial) }
    // The access token being typed stays in memory only: [TaskDraftSaver] leaves it out (#595).
    var token by rememberTypedSecret("task-ntfy-token:${editing.orEmpty()}:${initial.hashCode()}", initial.token)
    // Read when called, so two edits before the next frame both land.
    fun current() = saved.copy(token = token)
    fun update(d: TaskDraft) {
        token = d.token
        saved = d.copy(token = "")
    }
    val draft = current()
    var pickingStart by rememberSaveable { mutableStateOf(false) }
    val setup by viewModel.setup.collectAsStateWithLifecycle()
    val calendar = rememberCalendarAccess(viewModel)
    LaunchedEffect(Unit) { viewModel.refreshSetup() }
    // A template with a start time (the digests); a task from a chat or a copy may have a time too, but it's the user's own.
    val digest = editing == null && initial.firstRunAt != null && fromChat == null && initial.copied == null
    LocusSheet(
        title = editing?.let { stringResource(R.string.tasks_sheet_title_edit, it) } ?: if (digest) initial.title else stringResource(R.string.tasks_sheet_title_new),
        subtitle = stringResource(R.string.tasks_sheet_subtitle),
        onDismiss = onDismiss,
        // A changed prompt or schedule isn't lost to a stray tap outside (#554).
        unsavedChanges = draft != initial,
        action = stringResource(if (editing != null) R.string.tasks_sheet_save else R.string.tasks_sheet_create),
        // Open until it's saved, with what was typed; then it closes ([TaskEvent.Saved]).
        actionEnabled = draft.valid && !saving.running && (editing == null || draft.savesOver(initial)),
        dismissible = !saving.running,
        problem = saving.problem?.asString(),
        onAction = { onSave(draft) },
    ) {
        fromChat?.let { FromChatNote(it) }
        if (initial.copied != null) CopiedTaskNote()
        // The model its runs inherit is retiring: say so, and offer the replacement.
        editedTask?.takeIf { editing != null }?.let { item -> item.retirement?.let { TaskRetirementWarning(it, onSwitch = { viewModel.switchRetiredModel(item.task.id) }) } }
        ProseField(draft.title, { update(current().copy(title = it)) }, label = stringResource(R.string.tasks_sheet_name), singleLine = true)
        ProseField(draft.prompt, { update(current().copy(prompt = it)) }, label = stringResource(R.string.tasks_sheet_prompt), minLines = 3, maxLines = PROMPT_MAX_LINES)
        Text(stringResource(R.string.tasks_sheet_starts), style = LocusType.cardTitle)
        ChoiceRow(
            stringResource(R.string.tasks_sheet_starts),
            listOf(stringResource(R.string.tasks_sheet_mode_schedule), stringResource(R.string.tasks_sheet_mode_event)),
            selected = draft.mode.ordinal,
            onSelect = { update(current().copy(mode = StartMode.entries[it])) },
        )
        if (draft.mode == StartMode.SCHEDULE) {
            Text(stringResource(R.string.tasks_sheet_how_often), style = LocusType.cardTitle)
            ChoiceRow(
                stringResource(R.string.tasks_sheet_how_often),
                ScheduleIntervals.all.map { stringResource(it.shortRes) },
                selected = ScheduleIntervals.indexOf(draft.intervalMinutes),
                onSelect = { update(current().copy(intervalMinutes = ScheduleIntervals.all[it].minutes)) },
            )
            if (ScheduleIntervals.indexOf(draft.intervalMinutes) < 0) {
                SupportingText(stringResource(R.string.tasks_sheet_custom_interval, scheduleLabel(draft.intervalMinutes).lowercase()))
            }
            // When a new task starts: a time of day ("every day at 07:30") or right after saving. An edit asks for a
            // time of day only on whole days (daily, weekly); other periods keep their timing.
            if (editing == null) {
                StartingAt(draft, viewModel.zone(), viewModel.clock(), onPick = { pickingStart = true })
            } else if (runsOnDays(draft.intervalMinutes)) {
                TimeOfDay(draft, changed = draft.firstRunAt != initial.firstRunAt, viewModel.zone(), viewModel.clock(), onPick = { pickingStart = true })
            }
            if (digest) {
                if (initial.readsCalendar && !setup.calendarAllowed) CalendarAccessBanner(stringResource(R.string.tasks_sheet_digest_calendar), calendar.denied, calendar.request)
                if (setup.ntfyResults) {
                    SupportingText(stringResource(R.string.tasks_sheet_digest_ntfy))
                } else {
                    SettingsLink(SettingsDestination.Integrations, hint = stringResource(R.string.tasks_sheet_digest_ntfy_hint))
                }
            }
        } else {
            TriggerFields(draft, setup, calendar.denied, calendar.request) { update(it) }
        }
        Text(stringResource(R.string.tasks_sheet_only_run), style = LocusType.cardTitle)
        ConditionSwitches(draft.conditions) { update(current().copy(conditions = it)) }
        NotifyChoice(draft.notify, onChange = { update(current().copy(notify = it)) })
        KeepRunsChoice(draft.keepRuns, onChange = { update(current().copy(keepRuns = it)) })
    }
    SheetWhen(pickingStart) {
        TimeSheet(
            title = stringResource(if (editing == null) R.string.tasks_sheet_start_title else R.string.tasks_sheet_time_title),
            subtitle = stringResource(R.string.tasks_sheet_start_zone, zoneName(viewModel.zone())),
            minuteOfDay = draft.firstRunAt ?: nextWholeHour(viewModel.clock(), viewModel.zone()),
            onPick = { update(current().copy(firstRunAt = it)); pickingStart = false },
            onDismiss = { pickingStart = false },
            // A task being edited has no "right after saving": it would run straight away and drift again.
            clearLabel = if (editing == null) stringResource(R.string.tasks_sheet_start_now) else null,
            onClear = if (editing == null) ({ update(current().copy(firstRunAt = null)); pickingStart = false }) else null,
        )
    }
}

/**
 * "Time of day" for a task being edited on whole days: the time it runs at, or, for one that runs a period after
 * its last run, that and an offer to set one. Once another time is picked, the next three runs under it.
 */
@Composable
private fun TimeOfDay(draft: TaskDraft, changed: Boolean, zone: java.time.ZoneId, now: Long, onPick: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val at = draft.firstRunAt
    JoinedList {
        piece {
            ListRow(
                stringResource(R.string.tasks_sheet_time_title),
                subtitle = if (at != null) clockText(context, at) else stringResource(R.string.tasks_sheet_time_set),
                leading = { IconTile(LocusIcons.Clock) },
                trailing = { dev.locus.core.designsystem.RowChevron() },
                onClick = onPick,
            )
        }
    }
    if (at == null) {
        // What it does now: one period after each run, so the hour drifts.
        SupportingText(
            if (draft.intervalMinutes == ScheduleIntervals.DAILY.minutes) stringResource(R.string.tasks_sheet_time_unset_daily)
            else stringResource(R.string.tasks_sheet_time_unset, scheduleLabel(draft.intervalMinutes).lowercase()),
        )
    }
    if (at != null && changed) {
        val runs = nextRuns(at, draft.intervalMinutes, java.time.Instant.ofEpochMilli(now).atZone(zone))
        val flags = android.text.format.DateUtils.FORMAT_SHOW_TIME or android.text.format.DateUtils.FORMAT_SHOW_WEEKDAY or android.text.format.DateUtils.FORMAT_ABBREV_WEEKDAY or dateFlags(draft.intervalMinutes)
        val times = runs.joinToString(", ") { android.text.format.DateUtils.formatDateTime(context, it.toInstant().toEpochMilli(), flags) }
        SupportingText(stringResource(R.string.tasks_sheet_next_runs, times, zoneName(zone)))
    }
}

/**
 * [minuteOfDay] as a time in the phone's 12- or 24-hour format ("7:00 AM", "07:00"): the wall-clock time
 * itself, read in UTC, so a day the clocks change can't shift it.
 */
internal fun clockText(context: android.content.Context, minuteOfDay: Int): String =
    android.text.format.DateUtils.formatDateTime(
        context,
        minuteOfDay * MINUTE_MS,
        android.text.format.DateUtils.FORMAT_SHOW_TIME or android.text.format.DateUtils.FORMAT_UTC,
    )

/**
 * "Starting at 07:30" for a new scheduled task, as a row that opens the time picker, and the next three
 * runs in the phone's time zone under it ("Thu 07:30, Fri 07:30, Sat 07:30 · Nepal Time").
 */
@Composable
private fun StartingAt(draft: TaskDraft, zone: java.time.ZoneId, now: Long, onPick: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val at = draft.firstRunAt
    val runs = nextRuns(at, draft.intervalMinutes, java.time.Instant.ofEpochMilli(now).atZone(zone))
    // In the phone's 12- or 24-hour format, with the weekday for the list.
    fun format(run: java.time.ZonedDateTime, flags: Int) =
        android.text.format.DateUtils.formatDateTime(context, run.toInstant().toEpochMilli(), android.text.format.DateUtils.FORMAT_SHOW_TIME or flags)
    JoinedList {
        piece {
            ListRow(
                stringResource(R.string.tasks_sheet_start_title),
                subtitle = if (at != null) format(runs.first(), 0) else stringResource(R.string.tasks_sheet_start_now),
                subtitleMaxLines = 2,
                leading = { IconTile(LocusIcons.Clock) },
                trailing = { dev.locus.core.designsystem.RowChevron() },
                onClick = onPick,
            )
        }
    }
    val times = runs.joinToString(", ") { format(it, android.text.format.DateUtils.FORMAT_SHOW_WEEKDAY or android.text.format.DateUtils.FORMAT_ABBREV_WEEKDAY or dateFlags(draft.intervalMinutes)) }
    SupportingText(stringResource(R.string.tasks_sheet_next_runs, times, zoneName(zone)))
}

/** Runs more than a day apart are told apart by their date: "Fri, Jan 8, 1:15 PM", not the same Friday three times. */
private fun dateFlags(intervalMinutes: Long): Int =
    if (intervalMinutes > ScheduleIntervals.DAILY.minutes) android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_NO_YEAR or android.text.format.DateUtils.FORMAT_ABBREV_MONTH else 0

/** The time zone as people say it ("Nepal Time", "Central European Standard Time"), in the app's language. */
@Composable
private fun zoneName(zone: java.time.ZoneId): String {
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    return java.util.TimeZone.getTimeZone(zone).getDisplayName(false, java.util.TimeZone.LONG, locale)
}

private const val MINUTE_MS = 60_000L

/** The prompt field grows to this many lines, then scrolls inside, so a long prompt reads as one to scroll through (#681). */
private const val PROMPT_MAX_LINES = 10

/** Where the picker starts for a task with no start time yet: the next whole hour. */
internal fun nextWholeHour(now: Long, zone: java.time.ZoneId): Int = (java.time.Instant.ofEpochMilli(now).atZone(zone).hour + 1) % 24 * 60

/** The three run conditions, as WorkManager constraints (docs/design/battery-thermal.md). */
@Composable
private fun ConditionSwitches(conditions: TaskConditions, onChange: (TaskConditions) -> Unit) = JoinedList {
    piece {
        SwitchRow(
            stringResource(R.string.tasks_sheet_charging_title),
            conditions.requiresCharging,
            { onChange(conditions.copy(requiresCharging = it)) },
            subtitle = stringResource(R.string.tasks_sheet_charging_subtitle),
        )
    }
    piece {
        SwitchRow(
            stringResource(R.string.tasks_sheet_wifi_title),
            conditions.unmeteredOnly,
            { onChange(conditions.copy(unmeteredOnly = it)) },
            subtitle = stringResource(R.string.tasks_sheet_wifi_subtitle),
        )
    }
    piece {
        SwitchRow(
            stringResource(R.string.tasks_sheet_battery_title),
            conditions.batteryNotLow,
            { onChange(conditions.copy(batteryNotLow = it)) },
            subtitle = stringResource(R.string.tasks_sheet_battery_subtitle),
        )
    }
}
