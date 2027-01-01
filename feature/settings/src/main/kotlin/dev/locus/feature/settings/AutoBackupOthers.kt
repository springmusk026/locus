package dev.locus.feature.settings

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.backup.AutoBackupTakeOver
import dev.locus.core.data.backup.OtherBackups
import dev.locus.core.data.backup.recordedIn
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.AutoBackupSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The folder's automatic backups this phone has no record of, and the sheet that counts them too, if open. */
@Immutable
data class OtherBackupsState(val listed: OtherBackups? = null, val asking: OtherBackups? = null)

/**
 * Older automatic backups in the folder (docs/design/backup.md, "Taking over what is already there"). The folder
 * is listed on IO while the section is shown, again when what is recorded changes and when a run starts or ends.
 * Counting them records exactly what was listed when the sheet opened; [onFailed] shows the couldn't-save banner.
 */
class AutoBackupOthers(
    private val takeOver: AutoBackupTakeOver,
    settings: Flow<AutoBackupSettings>,
    running: Flow<Boolean>,
    private val scope: CoroutineScope,
    private val onFailed: () -> Unit,
) {
    private data class Listing(val enabled: Boolean, val folderUri: String?, val recorded: Set<String>, val writing: String?)

    private val asking = MutableStateFlow<OtherBackups?>(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val listed: StateFlow<OtherBackups?> = combine(
        settings.map { s -> Listing(s.enabled, s.folderUri, s.folderUri?.let(s::recordedIn).orEmpty(), s.writing) }.distinctUntilChanged(),
        running.distinctUntilChanged(),
    ) { listing, _ -> listing }
        .mapLatest { if (it.enabled && it.folderUri != null) list() else null }
        .stateIn(scope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    val state: Flow<OtherBackupsState> = combine(listed, asking) { l, a -> OtherBackupsState(l, a) }

    /** "Count them too": the sheet opens with what is listed now. */
    fun ask() {
        asking.value = listed.value?.takeIf { it.names.isNotEmpty() }
    }

    fun confirm() {
        val shown = asking.value ?: return
        asking.value = null
        scope.launch {
            @Suppress("TooGenericExceptionCaught") // Shown as the couldn't-save banner, never a crash.
            try {
                takeOver.countToo(shown)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onFailed()
            }
        }
    }

    fun dismiss() {
        asking.value = null
    }

    @Suppress("TooGenericExceptionCaught") // Nothing extra shows when the folder can't be read.
    private suspend fun list(): OtherBackups? = try {
        takeOver.unrecorded()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

/** Beside the number to keep: older automatic backups are left alone, with the action that counts them too. */
@Composable
internal fun OtherBackupsNote(state: AutoBackupUiState, actions: AutoBackupActions) {
    val count = state.otherBackups
    Banner(
        text = pluralStringResource(R.plurals.settings_auto_backup_others, count, count),
        tone = Tone.Neutral,
        modifier = NotePadding,
        actions = { TextButton(onClick = actions.onCountOthers, enabled = !state.running) { Text(stringResource(R.string.settings_auto_backup_count_too)) } },
    )
}

/** Asks before counting them: the oldest are deleted after the next backup, so only the number to keep remain. */
@Composable
internal fun OtherBackupsSheet(state: AutoBackupUiState, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    SheetFor(state.askingOthers?.let { it to state }) { (count, state) ->
        ConfirmSheet(
            title = pluralStringResource(R.plurals.settings_auto_backup_count_title, count, count),
            message = pluralStringResource(R.plurals.settings_auto_backup_count_message, state.keep, state.keep),
            confirmLabel = stringResource(R.string.settings_auto_backup_count_too),
            tone = Tone.Critical,
            confirmEnabled = !state.running,
            onConfirm = onConfirm,
            onDismiss = onDismiss,
        )
    }
}
