package dev.locus.feature.settings

import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Segmented
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.AutoBackupOutcome
import dev.locus.core.model.AutoBackupSettings
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date

/** What the automatic-backups section can do; the route wires it to [AutoBackupViewModel]. */
@Immutable
internal class AutoBackupActions(
    val onSwitch: (Boolean) -> Unit = {},
    val onEveryDays: (Int) -> Unit = {},
    val onKeep: (Int) -> Unit = {},
    val onPickFolder: () -> Unit = {},
    val onChangePassword: () -> Unit = {},
    val onBackUpNow: () -> Unit = {},
    val onDismissNotice: () -> Unit = {},
    /** "Count them too": opens the sheet that counts the folder's other automatic backups. */
    val onCountOthers: () -> Unit = {},
) {
    companion object {
        val None = AutoBackupActions()
    }
}

/** Which password sheet is open: turning on (the folder picker follows), or a new password. */
internal enum class AutoPasswordSheet { None, Setup, Change }

/**
 * The route's side of automatic backups: the password sheet and the folder picker. Turning on asks for
 * the password first, then the folder; both are needed before anything is scheduled. With a locked chat, what makes
 * backups or decides who can open them asks for the unlock first ([BackupUnlock]).
 */
@Stable
internal class AutoBackupController(
    val viewModel: AutoBackupViewModel,
    sheetState: MutableState<AutoPasswordSheet>,
    private val folderPicker: ManagedActivityResultLauncher<Uri?, Uri?>,
    private val unlock: BackupUnlock,
) {
    var sheet by sheetState

    val actions = AutoBackupActions(
        onSwitch = { on -> if (on) unlocked { sheet = AutoPasswordSheet.Setup } else viewModel.turnOff() },
        onEveryDays = viewModel::setEveryDays,
        onKeep = viewModel::setKeep,
        onPickFolder = { unlocked { folderPicker.launch(null) } },
        onChangePassword = { unlocked { sheet = AutoPasswordSheet.Change } },
        onBackUpNow = { unlocked { viewModel.backUpNow() } },
        onDismissNotice = viewModel::dismissNotices,
        onCountOthers = viewModel.others::ask,
    )

    private fun unlocked(action: () -> Unit) = unlock.run(BackupUnlockPlace.Automatic, action)

    fun passwordDone(password: String) {
        val setup = sheet == AutoPasswordSheet.Setup
        unlocked {
            sheet = AutoPasswordSheet.None
            if (setup) {
                viewModel.setupPassword(password)
                folderPicker.launch(null)
            } else {
                viewModel.changePassword(password)
            }
        }
    }

    fun dismiss() {
        sheet = AutoPasswordSheet.None
        viewModel.cancelPassword()
    }
}

@Composable
internal fun rememberAutoBackupController(viewModel: AutoBackupViewModel, unlock: BackupUnlock): AutoBackupController {
    // Only which sheet is open is saved; the password itself stays in the view model.
    val sheet = rememberSaveable { mutableStateOf(AutoPasswordSheet.None) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { viewModel.pickedFolder(it) }
    // The route's view model is the same for as long as the route is shown.
    return remember(sheet, picker, unlock) { autoBackupController(viewModel, sheet, picker, unlock) }
}

private fun autoBackupController(
    viewModel: AutoBackupViewModel,
    sheet: MutableState<AutoPasswordSheet>,
    picker: ManagedActivityResultLauncher<Uri?, Uri?>,
    unlock: BackupUnlock,
) = AutoBackupController(viewModel, sheet, picker, unlock)

/** Whether Locus may post notifications, checked again each time the screen comes back (the user may change it). */
@Composable
internal fun rememberNotificationsOff(): Boolean {
    val context = LocalContext.current
    var off by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        off = !NotificationManagerCompat.from(context).areNotificationsEnabled()
        onPauseOrDispose {}
    }
    return off
}

/** The same new-password sheet as a manual backup (the same strength rules, autofill off), and counting others. */
@Composable
internal fun AutoBackupSheets(controller: AutoBackupController, state: AutoBackupUiState, unlockProblem: BackupUnlockProblem? = null) {
    OtherBackupsSheet(state, onConfirm = controller.viewModel.others::confirm, onDismiss = controller.viewModel.others::dismiss)
    SheetWhen(controller.sheet != AutoPasswordSheet.None) {
        NewPasswordSheet(
            includesVault = false,
            fields = controller.viewModel.passwords,
            onDismiss = controller::dismiss,
            onDone = controller::passwordDone,
            problem = unlockProblem?.let { stringResource(it.message) },
        )
    }
}

/** Settings → Backup & restore → Automatic backups (docs/design/backup.md, "Automatic backups"). */
internal fun LazyListScope.autoBackupSection(state: AutoBackupUiState, actions: AutoBackupActions, enabled: Boolean, unlockProblem: BackupUnlockProblem? = null) {
    item { SectionLabel(stringResource(R.string.settings_auto_backup_section), large = true) }
    item { AutoBackupCard(state, actions) }
    unlockProblem(unlockProblem, BackupUnlockPlace.Automatic)
    if (state.enabled && state.otherBackups > 0) item { OtherBackupsNote(state, actions) }
    if (state.saveFailed) {
        item {
            Banner(text = stringResource(R.string.settings_auto_backup_save_failed), tone = Tone.Critical, modifier = NotePadding, onDismiss = actions.onDismissNotice)
        }
    }
    if (state.enabled) {
        item { AutoBackupProblem(state, actions) }
        if (state.lastKeysUnread) item { Banner(stringResource(R.string.settings_auto_backup_keys_unread), Tone.Caution, NotePadding) }
        if (state.notificationsOff) {
            item { Banner(text = stringResource(R.string.settings_auto_backup_notifications_off), tone = Tone.Caution, modifier = NotePadding) }
        }
        item { AutoBackupRun(state, actions, enabled) }
    }
    if (state.folderRefused) {
        item {
            Banner(
                text = stringResource(R.string.settings_auto_backup_folder_refused),
                tone = Tone.Caution,
                modifier = NotePadding,
                onDismiss = actions.onDismissNotice,
            )
        }
    }
    item { SectionNote(stringResource(R.string.settings_auto_backup_note), NotePadding) }
}

@Composable
private fun AutoBackupCard(state: AutoBackupUiState, actions: AutoBackupActions) {
    JoinedList {
        piece {
            SwitchRow(
                title = stringResource(R.string.settings_auto_backup_switch),
                modifier = Modifier.setting(Setting.AutoBackup),
                checked = state.enabled,
                onCheckedChange = actions.onSwitch,
                subtitle = stringResource(if (state.enabled) R.string.settings_auto_backup_switch_on else R.string.settings_auto_backup_switch_off),
                icon = LocusIcons.Clock,
            )
        }
        if (!state.enabled) return@JoinedList
        piece {
            Choice(
                title = stringResource(R.string.settings_auto_backup_frequency),
                options = listOf(stringResource(R.string.settings_auto_backup_daily), stringResource(R.string.settings_auto_backup_weekly)),
                selected = if (state.everyDays >= AutoBackupSettings.WEEKLY) 1 else 0,
                onSelect = { actions.onEveryDays(if (it == 1) AutoBackupSettings.WEEKLY else AutoBackupSettings.DAILY) },
            )
        }
        // The whole row opens the picker: a "Change" button beside the name wrapped letter by letter at 200%.
        piece {
            ListRow(
                title = stringResource(R.string.settings_auto_backup_folder),
                subtitle = state.folderName ?: stringResource(R.string.settings_auto_backup_folder_none),
                subtitleMaxLines = 2,
                titleMaxLines = 2,
                onClick = actions.onPickFolder,
                leading = { IconTile(LocusIcons.Folder) },
                trailing = { RowChevron() },
            )
        }
        piece {
            val numbers = NumberFormat.getIntegerInstance(LocalResources.current.configuration.locales[0])
            Choice(
                title = stringResource(R.string.settings_auto_backup_keep),
                options = AutoBackupSettings.KEEP_CHOICES.map { numbers.format(it) },
                selected = AutoBackupSettings.KEEP_CHOICES.indexOf(state.keep).coerceAtLeast(0),
                onSelect = { actions.onKeep(AutoBackupSettings.KEEP_CHOICES[it]) },
                note = stringResource(R.string.settings_auto_backup_keep_note),
            )
        }
        piece {
            ListRow(
                title = stringResource(R.string.settings_auto_backup_password),
                subtitle = stringResource(R.string.settings_auto_backup_password_subtitle),
                subtitleMaxLines = 4,
                onClick = actions.onChangePassword,
                leading = { IconTile(LocusIcons.Key) },
                trailing = { RowChevron() },
            )
        }
    }
}

/** A titled choice inside the card: a segmented control under its label, and a line under it. */
@Composable
private fun Choice(title: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit, note: String? = null) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Text(title, style = LocusType.rowTitle, modifier = Modifier.semantics { heading() })
        Segmented(options, selected = selected, onSelect = onSelect, modifier = Modifier.fillMaxWidth())
        if (note != null) SupportingText(note, style = LocusType.rowSupporting)
    }
}

/** Why the last automatic backup didn't happen, with the one thing that fixes it. Nothing when it worked. */
@Composable
private fun AutoBackupProblem(state: AutoBackupUiState, actions: AutoBackupActions) {
    val (text, action) = when (state.lastOutcome) {
        AutoBackupOutcome.FolderLost -> stringResource(R.string.settings_auto_backup_folder_lost) to
            (stringResource(R.string.settings_auto_backup_pick_again) to actions.onPickFolder)
        AutoBackupOutcome.KeyLost -> stringResource(R.string.settings_auto_backup_key_lost) to
            (stringResource(R.string.settings_auto_backup_enter_password) to actions.onChangePassword)
        AutoBackupOutcome.PasswordNeeded -> stringResource(R.string.settings_auto_backup_password_needed) to
            (stringResource(R.string.settings_auto_backup_enter_password) to actions.onChangePassword)
        // The localized line, then the system's own detail (often English) on a line of its own.
        AutoBackupOutcome.Failed -> listOfNotNull(stringResource(R.string.settings_auto_backup_failed), state.lastMessage).joinToString("\n") to
            (stringResource(R.string.settings_backup_try_again) to actions.onBackUpNow)
        AutoBackupOutcome.KeyUnavailable -> stringResource(R.string.settings_auto_backup_key_unavailable) to
            (stringResource(R.string.settings_backup_try_again) to actions.onBackUpNow)
        AutoBackupOutcome.OutOfTime -> stringResource(R.string.settings_auto_backup_out_of_time) to
            (stringResource(R.string.settings_backup_try_again) to actions.onBackUpNow)
        AutoBackupOutcome.Success, null -> return
    }
    val lost = state.lastOutcome == AutoBackupOutcome.KeyLost || state.lastOutcome == AutoBackupOutcome.PasswordNeeded
    Banner(
        text = text,
        tone = Tone.Critical,
        modifier = NotePadding,
        title = if (lost) stringResource(R.string.settings_auto_backup_reenter_title) else null,
        actions = { TextButton(onClick = action.second, enabled = !state.running) { Text(action.first) } },
    )
}

/** The last run, and "Back up now" (it shows while a backup runs). */
@Composable
private fun AutoBackupRun(state: AutoBackupUiState, actions: AutoBackupActions, enabled: Boolean) {
    val running = stringResource(R.string.settings_auto_backup_running)
    JoinedList(NotePadding) {
        piece {
            ListRow(
                title = stringResource(R.string.settings_auto_backup_last),
                subtitle = lastRunText(state),
                subtitleMaxLines = 3,
                leading = { IconTile(LocusIcons.Clock) },
            )
        }
        piece {
            ListRow(
                title = stringResource(R.string.settings_auto_backup_now),
                subtitle = if (state.running) running else stringResource(R.string.settings_auto_backup_now_subtitle),
                subtitleMaxLines = 2,
                onClick = actions.onBackUpNow,
                enabled = enabled && !state.running,
                leading = { IconTile(LocusIcons.Import) },
                trailing = { if (state.running) InlineSpinner(contentDescription = running) else RowChevron() },
            )
        }
    }
}

@Composable
private fun lastRunText(state: AutoBackupUiState): String {
    val at = state.lastRunAt ?: return stringResource(R.string.settings_auto_backup_never)
    val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(at))
    return stringResource(if (state.lastOutcome == AutoBackupOutcome.Success) R.string.settings_auto_backup_last_ok else R.string.settings_auto_backup_last_failed, time)
}
