package dev.locus.feature.settings

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.device.CalendarData
import dev.locus.core.data.device.Reminders
import dev.locus.core.data.device.TextSelectionMenu
import dev.locus.core.data.device.WritableCalendar
import dev.locus.core.data.device.pickedFrom
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.color
import dev.locus.core.designsystem.Tone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import dev.locus.core.designsystem.RadioRow

/** Where Locus stands with calendar access. */
enum class CalendarAccess { ALLOWED, NOT_ASKED, BLOCKED }

/** What the phone tells this page: access, the calendars Locus could write to, and reminder delivery. */
data class PhoneProbe(
    val access: CalendarAccess = CalendarAccess.NOT_ASKED,
    val calendars: List<WritableCalendar> = emptyList(),
    val exactAlarms: Boolean = true,
    val notifications: Boolean = true,
    val loaded: Boolean = false,
)

data class PhoneUiState(
    val probe: PhoneProbe = PhoneProbe(),
    /** The calendar picked in Settings (id), or null before one is picked. */
    val chosenId: Long? = null,
    val chosenName: String = "",
    /** Reminders still to come. */
    val upcoming: Int = 0,
) {
    /** The calendar shown as selected: the picked one, else the one the first write would pick (primary, else first). */
    val selectedId: Long? get() = chosenId ?: (probe.calendars.firstOrNull { it.primary } ?: probe.calendars.firstOrNull())?.id
}

/** Settings → Phone and automation: which calendar Locus may change, and how reminders arrive (docs/design/phone-integrations.md). */
@HiltViewModel
class PhoneViewModel @Inject constructor(
    private val settings: SettingsRepository,
    private val calendar: CalendarData,
    private val reminders: Reminders,
) : ViewModel() {
    private val probe = MutableStateFlow(PhoneProbe())

    val state: StateFlow<PhoneUiState> = combine(probe, settings.settings) { p, s ->
        PhoneUiState(p, chosenId(s.phone, p.calendars), s.phone.calendarName, s.reminders.count { it.upcoming })
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PhoneUiState())

    /** Reads access, calendars and alarm and notification state again; [blocked] after Android declined without a prompt. */
    fun refresh(blocked: Boolean = false) = viewModelScope.launch {
        probe.value = withContext(Dispatchers.IO) {
            val allowed = calendar.hasWriteAccess()
            PhoneProbe(
                access = when {
                    allowed -> CalendarAccess.ALLOWED
                    blocked || probe.value.access == CalendarAccess.BLOCKED -> CalendarAccess.BLOCKED
                    else -> CalendarAccess.NOT_ASKED
                },
                calendars = if (allowed) runCatching { calendar.writableCalendars() }.getOrDefault(emptyList()) else emptyList(),
                exactAlarms = reminders.exactTiming(),
                notifications = reminders.canNotify(),
                loaded = true,
            )
        }
    }

    /** The picked calendar's id on this phone, as the calendar tools find it; the saved one when it isn't among [calendars]. */
    private fun chosenId(picked: dev.locus.core.model.PhoneSettings, calendars: List<WritableCalendar>): Long? {
        val found = picked.pickedFrom(calendars)
        // Another calendar under the saved id isn't the picked one: nothing shows as chosen.
        return found?.id ?: picked.calendarId?.let { id -> if (calendars.any { it.id == id }) GONE else id }
    }

    fun pick(c: WritableCalendar) = viewModelScope.launch {
        settings.setPhone { it.copy(calendarId = c.id, calendarName = c.name, calendarAccount = c.account) }
    }

    private companion object {
        /** An id no calendar has. */
        const val GONE = -1L
    }
}

@Composable
internal fun PhoneRoute(onBack: () -> Unit, viewModel: PhoneViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = androidx.activity.compose.LocalActivity.current
    var rationale by rememberSaveable { mutableStateOf(false) }
    // Android keeps it (the component's enabled state); read again on resume, as it isn't a setting of Locus's.
    var textMenu by remember { mutableStateOf(TextSelectionMenu.isOn(context)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val granted = result.values.all { it }
        // Android shows no prompt again after two denials; then only App info can turn it on.
        val blocked = !granted && activity?.let { !ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.WRITE_CALENDAR) } == true
        viewModel.refresh(blocked)
    }
    LifecycleResumeEffect(Unit) {
        viewModel.refresh()
        textMenu = TextSelectionMenu.isOn(context)
        onPauseOrDispose { }
    }
    SheetWhen(rationale) {
        CalendarRationaleSheet(
            onContinue = { rationale = false; launcher.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)) },
            onDismiss = { rationale = false },
        )
    }
    PhoneSettings(
        state,
        onBack = onBack,
        onAllowCalendar = { rationale = true },
        onPick = viewModel::pick,
        onAppInfo = { PhoneSystemPages.appInfo(context) },
        onExactAlarms = { PhoneSystemPages.exactAlarms(context) },
        onNotifications = { PhoneSystemPages.notifications(context) },
        textMenu = textMenu,
        onTextMenu = { on ->
            TextSelectionMenu.set(context, on)
            textMenu = TextSelectionMenu.isOn(context)
        },
        automation = rememberAutomationSections(),
    )
}

/** Android's own pages this one sends the user to. */
object PhoneSystemPages {
    fun appInfo(context: Context) = open(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))

    /** "Alarms & reminders" for Locus (API 31+), with the package as Android's docs ask. */
    fun exactAlarms(context: Context) {
        if (Build.VERSION.SDK_INT >= 31) open(context, Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, "package:${context.packageName}".toUri()))
    }

    fun notifications(context: Context) = open(context, Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))

    /** Android's security page, where a screen lock is set (Lock Locus needs one; docs/design/app-lock.md). */
    fun security(context: Context) {
        try {
            context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    private fun open(context: Context, intent: Intent) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            appInfoFallback(context)
        }
    }

    private fun appInfoFallback(context: Context) {
        runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}

/** Locus's explanation before Android's calendar prompt, here and when a calendar tool first needs it. */
@Composable
fun CalendarRationaleSheet(onContinue: () -> Unit, onDismiss: () -> Unit, title: String = stringResource(R.string.settings_phone_rationale_title), message: String = stringResource(R.string.settings_phone_rationale_text)) {
    ConfirmSheet(
        title = title,
        confirmLabel = stringResource(R.string.settings_phone_rationale_continue),
        onConfirm = onContinue,
        onDismiss = onDismiss,
        message = message,
        dismissLabel = stringResource(R.string.settings_phone_not_now),
    )
}

/** When Android won't show its prompt again: what to do, with a way to App info. */
@Composable
fun PermissionBlockedSheet(message: String, onAppInfo: () -> Unit, onDismiss: () -> Unit) {
    ConfirmSheet(
        title = stringResource(R.string.settings_phone_blocked_title),
        confirmLabel = stringResource(R.string.settings_phone_blocked_open),
        onConfirm = onAppInfo,
        onDismiss = onDismiss,
        message = message,
        dismissLabel = stringResource(R.string.settings_phone_not_now),
    )
}

@Composable
internal fun PhoneSettings(
    state: PhoneUiState,
    onBack: () -> Unit,
    onAllowCalendar: () -> Unit,
    onPick: (WritableCalendar) -> Unit,
    onAppInfo: () -> Unit,
    onExactAlarms: () -> Unit,
    onNotifications: () -> Unit,
    textMenu: Boolean = true,
    onTextMenu: (Boolean) -> Unit = {},
    /** Other apps starting tasks, and Locus as the assistant ([automationSections]). */
    automation: LazyListScope.() -> Unit = {},
) {
    val probe = state.probe
    SettingsPageScaffold(stringResource(R.string.settings_phone_title), onBack) {
        item { SectionLabel(stringResource(R.string.settings_phone_calendar_section), Modifier.setting(Setting.Calendar), large = true) }
        item {
            JoinedList {
                when {
                    !probe.loaded -> piece { ListRow(stringResource(R.string.settings_phone_checking), leading = { IconTile(LocusIcons.Calendar) }) }
                    // Whole rows are the buttons (with a chevron): a text button beside the words squeezes them at a large font.
                    probe.access == CalendarAccess.NOT_ASKED -> piece {
                        ListRow(
                            title = stringResource(R.string.settings_phone_allow_title),
                            subtitle = stringResource(R.string.settings_phone_allow_subtitle),
                            titleMaxLines = 2,
                            subtitleMaxLines = Int.MAX_VALUE,
                            onClick = onAllowCalendar,
                            leading = { IconTile(LocusIcons.Calendar) },
                            trailing = { RowChevron() },
                        )
                    }
                    probe.access == CalendarAccess.BLOCKED -> piece {
                        ListRow(
                            title = stringResource(R.string.settings_phone_off_title),
                            subtitle = stringResource(R.string.settings_phone_off_subtitle),
                            titleMaxLines = 2,
                            subtitleMaxLines = Int.MAX_VALUE,
                            onClick = onAppInfo,
                            leading = { IconTile(LocusIcons.Calendar, tint = Tone.Caution.color()) },
                            trailing = { RowChevron() },
                        )
                    }
                    probe.calendars.isEmpty() -> piece {
                        ListRow(
                            title = stringResource(R.string.settings_phone_none_title),
                            subtitle = stringResource(R.string.settings_phone_none_subtitle),
                            subtitleMaxLines = Int.MAX_VALUE,
                            leading = { IconTile(LocusIcons.Calendar) },
                        )
                    }
                    else -> probe.calendars.forEach { c ->
                        piece {
                            val selected = c.id == state.selectedId
                            RadioRow(
                                title = c.name,
                                selected = selected,
                                onSelect = { onPick(c) },
                                subtitle = listOfNotNull(
                                    c.account.takeIf { it.isNotBlank() && it != c.name },
                                    stringResource(R.string.settings_phone_calendar_default).takeIf { c.primary && state.chosenId == null },
                                ).takeIf { it.isNotEmpty() }?.let { summaryJoin(it) },
                                titleMaxLines = 2,
                                leading = { IconTile(LocusIcons.Calendar) },
                            )
                        }
                    }
                }
            }
        }
        // A picked calendar that has gone (account removed, made read-only) is said plainly.
        if (probe.access == CalendarAccess.ALLOWED && state.chosenId != null && probe.calendars.none { it.id == state.chosenId }) {
            item {
                SectionNote(stringResource(R.string.settings_phone_gone_note, state.chosenName.ifBlank { stringResource(R.string.settings_phone_gone_name) }), NotePadding)
            }
        }
        item {
            SectionNote(
                stringResource(R.string.settings_phone_calendar_note),
                NotePadding,
            )
        }
        item { SectionLabel(stringResource(R.string.settings_phone_reminders_section), large = true) }
        item {
            JoinedList {
                // Below Android 12 exact alarms need no grant, so there's nothing to open.
                piece {
                    val canChangeExact = Build.VERSION.SDK_INT >= 31
                    ListRow(
                        title = stringResource(R.string.settings_phone_exact_title),
                        modifier = Modifier.setting(Setting.ReminderTiming),
                        subtitle = stringResource(if (probe.exactAlarms) R.string.settings_phone_exact_on else R.string.settings_phone_exact_off),
                        subtitleMaxLines = Int.MAX_VALUE,
                        onClick = onExactAlarms.takeIf { canChangeExact },
                        leading = { IconTile(LocusIcons.Clock) },
                        trailing = { if (canChangeExact) RowChevron() },
                    )
                }
                piece {
                    ListRow(
                        title = stringResource(R.string.settings_phone_notifications_title),
                        modifier = Modifier.setting(Setting.Notifications),
                        subtitle = stringResource(if (probe.notifications) R.string.settings_phone_notifications_on else R.string.settings_phone_notifications_off),
                        subtitleMaxLines = Int.MAX_VALUE,
                        onClick = onNotifications,
                        leading = { if (probe.notifications) IconTile(LocusIcons.Check) else IconTile(LocusIcons.Alert, tint = Tone.Critical.color()) },
                        trailing = { RowChevron() },
                    )
                }
            }
        }
        item {
            SectionNote(
                if (state.upcoming > 0) {
                    pluralStringResource(R.plurals.settings_phone_reminders_note_upcoming, state.upcoming, state.upcoming)
                } else {
                    stringResource(R.string.settings_phone_reminders_note)
                },
                NotePadding,
            )
        }
        // "Locus" in other apps' text-selection menu (docs/design/everyday-tools.md).
        item { SectionLabel(stringResource(R.string.settings_phone_text_section), large = true) }
        item {
            JoinedList {
                piece {
                    SwitchRow(
                        title = stringResource(R.string.settings_phone_text_title),
                        modifier = Modifier.setting(Setting.TextSelection),
                        subtitle = stringResource(R.string.settings_phone_text_subtitle),
                        checked = textMenu,
                        onCheckedChange = onTextMenu,
                        icon = LocusIcons.Edit,
                    )
                }
            }
        }
        item { SectionNote(stringResource(R.string.settings_phone_text_note), NotePadding) }
        automation()
    }
}
