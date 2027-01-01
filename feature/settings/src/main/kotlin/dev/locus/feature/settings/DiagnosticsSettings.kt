package dev.locus.feature.settings

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.agent.WakeLockBudget
import dev.locus.core.data.diagnostics.DiagnosticEntry
import dev.locus.core.data.diagnostics.DiagnosticKind
import dev.locus.core.data.diagnostics.DiagnosticsRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.relativeTime
import dev.locus.core.ondevice.OnDeviceModels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltViewModel
internal class DiagnosticsViewModel @Inject constructor(
    private val diagnostics: DiagnosticsRepository,
    private val wakeBudget: WakeLockBudget,
    private val onDevice: OnDeviceModels,
    settings: SettingsRepository,
) : ViewModel() {
    val entries = diagnostics.entries

    private val _memory = MutableStateFlow<MemoryReading?>(null)

    /** This process's anonymous memory and the phone's Play limits (#658); null until the first read. */
    val memory: StateFlow<MemoryReading?> = _memory.asStateFlow()

    /** Wake-lock time Locus used in the last 24 hours (docs/design/stay-awake.md); 0 until the ledger is read. */
    val wakeUsedMs = wakeBudget.used

    /** Settings → Battery & heat → Keep long runs going: the limit that time is shown against. */
    val longRuns = settings.settings.map { it.power.longRuns }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), false)

    init {
        // Off the main thread: on a cold start straight into Settings this is the ledger's first read (#748). It also
        // drops from the total the entries that left the 24-hour window since the last run.
        viewModelScope.launch(Dispatchers.IO) { wakeBudget.refresh() }
        viewModelScope.launch(Dispatchers.IO) { diagnostics.refresh() }
    }

    /** The scrubbed report, handed to [onReady] for the share sheet. Only on the user's tap. */
    fun share(onReady: (String) -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        val text = diagnostics.shareText()
        launch(Dispatchers.Main) { onReady(text) }
    }

    fun clear() = viewModelScope.launch(Dispatchers.IO) { diagnostics.clear() }

    /** Reads the Memory row again, off the main thread: on every resume of the page. */
    fun readMemory() = viewModelScope.launch(Dispatchers.IO) {
        val status = runCatching { File("/proc/self/status").readText() }.getOrNull()
        _memory.value = MemoryReading(status?.let(MemoryReading::anonymousFromStatus), onDevice.deviceMemory().totalBytes)
    }
}

/** Recent crashes, exits Android recorded, and storage problems, kept on the phone; Share and Clear. */
@Composable
internal fun DiagnosticsRoute(
    onBack: () -> Unit,
    onOpenSelfTest: () -> Unit = {},
    onOpenStorage: () -> Unit = {},
    viewModel: DiagnosticsViewModel = hiltViewModel(),
) {
    val entries by viewModel.entries.collectAsStateWithLifecycle()
    val wakeUsedMs by viewModel.wakeUsedMs.collectAsStateWithLifecycle()
    val longRuns by viewModel.longRuns.collectAsStateWithLifecycle()
    val memory by viewModel.memory.collectAsStateWithLifecycle()
    LifecycleResumeEffect(viewModel) {
        viewModel.readMemory()
        onPauseOrDispose {}
    }
    val context = LocalContext.current
    // Read here, since the share callback runs outside composition.
    val shareSubject = stringResource(R.string.settings_diagnostics_share_subject)
    val shareTitle = stringResource(R.string.settings_diagnostics_share_title)
    DiagnosticsSettings(
        entries = entries,
        wakeUsedMs = wakeUsedMs,
        longRuns = longRuns,
        memory = memory,
        onBack = onBack,
        onShare = {
            viewModel.share { text ->
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, shareSubject).putExtra(Intent.EXTRA_TEXT, text)
                context.startActivity(Intent.createChooser(send, shareTitle))
            }
        },
        onClear = viewModel::clear,
        onOpenSelfTest = onOpenSelfTest,
        onOpenStorage = onOpenStorage,
    )
}

@Composable
internal fun DiagnosticsSettings(
    entries: List<DiagnosticEntry>,
    onBack: () -> Unit,
    onShare: () -> Unit,
    onClear: () -> Unit,
    onOpenSelfTest: () -> Unit = {},
    onOpenStorage: () -> Unit = {},
    wakeUsedMs: Long = 0,
    longRuns: Boolean = false,
    memory: MemoryReading? = null,
) {
    var confirmClear by remember { mutableStateOf(false) }
    SettingsPageScaffold(stringResource(R.string.settings_diagnostics_title), onBack) {
        item { SectionLabel(stringResource(R.string.settings_diagnostics_tools_section), large = true) }
        item {
            JoinedList {
                piece {
                    ListRow(
                        title = stringResource(R.string.settings_selftest_title),
                        subtitle = stringResource(R.string.settings_diagnostics_self_test_subtitle),
                        subtitleMaxLines = 2,
                        onClick = onOpenSelfTest,
                        leading = { IconTile(LocusIcons.Check) },
                        trailing = { RowChevron() },
                    )
                }
                piece {
                    ListRow(
                        title = stringResource(R.string.settings_storage_title),
                        subtitle = stringResource(R.string.settings_diagnostics_storage_subtitle),
                        subtitleMaxLines = 2,
                        onClick = onOpenStorage,
                        leading = { IconTile(LocusIcons.Folder) },
                        trailing = { RowChevron() },
                    )
                }
            }
        }
        item { SectionLabel(stringResource(R.string.settings_diagnostics_battery_section), large = true) }
        item {
            JoinedList {
                piece {
                    val (used, total) = wakeBudgetMinutes(wakeUsedMs, longRuns)
                    ListRow(
                        title = stringResource(R.string.settings_diagnostics_wake_title),
                        modifier = Modifier.setting(Setting.WakeTime),
                        subtitle = stringResource(R.string.settings_diagnostics_wake_subtitle, used, total),
                        subtitleMaxLines = 2,
                        titleMaxLines = 2,
                        leading = { IconTile(LocusIcons.Clock) },
                    )
                }
            }
        }
        item { SectionLabel(stringResource(R.string.settings_diagnostics_memory_section), Modifier.setting(Setting.PhoneMemory), large = true) }
        item { JoinedList { piece { MemoryRow(memory)  }
        } }
        item { SectionLabel(stringResource(R.string.settings_diagnostics_problems_section), Modifier.setting(Setting.Problems), large = true) }
        item {
            SectionNote(
                stringResource(R.string.settings_diagnostics_problems_note),
                NotePadding,
            )
        }
        if (entries.isEmpty()) {
            item { EmptyState(stringResource(R.string.settings_diagnostics_empty_title), stringResource(R.string.settings_diagnostics_empty_body), icon = LocusIcons.Check) }
        } else {
            item {
                JoinedList(Modifier.padding(top = Spacing.md)) {
                    entries.forEach { entry ->
                        piece { DiagnosticRow(entry) }
                    }
                }
            }
            item {
                JoinedList(Modifier.padding(top = Spacing.md)) {
                    piece {
                        ListRow(
                            title = stringResource(R.string.settings_diagnostics_share_row_title),
                            subtitle = stringResource(R.string.settings_diagnostics_share_row_subtitle),
                            subtitleMaxLines = 2,
                            onClick = onShare,
                            leading = { IconTile(LocusIcons.Share) },
                        )
                    }
                    piece {
                        ListRow(
                            title = stringResource(R.string.settings_diagnostics_clear),
                            subtitle = stringResource(R.string.settings_diagnostics_clear_subtitle),
                            subtitleMaxLines = 2,
                            onClick = { confirmClear = true },
                            leading = { IconTile(LocusIcons.Trash) },
                        )
                    }
                }
            }
        }
    }
    SheetWhen(confirmClear) {
        ConfirmSheet(
            title = stringResource(R.string.settings_diagnostics_clear_title),
            message = stringResource(R.string.settings_diagnostics_clear_message),
            confirmLabel = stringResource(R.string.settings_diagnostics_clear),
            tone = Tone.Critical,
            onConfirm = { onClear(); confirmClear = false },
            onDismiss = { confirmClear = false },
        )
    }
}

/** "412 MB now" and Play's limits on this phone ([memoryLines]); "Reading…" on the first frame. */
@Composable
private fun MemoryRow(memory: MemoryReading?) {
    ListRow(
        title = stringResource(R.string.settings_diagnostics_memory_title),
        subtitle = memoryLines(LocalResources.current, memory).joinToString("\n"),
        subtitleMaxLines = 8,
        titleMaxLines = 2,
        leading = { IconTile(LocusIcons.Gauge) },
    )
}

@Composable
private fun DiagnosticRow(entry: DiagnosticEntry) {
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    Column {
        ListRow(
            title = entry.title,
            subtitle = summaryJoin(entry.kind.words(), relativeTime(entry.at)),
            // The title says what happened: it wraps rather than being cut, and has the row's whole width.
            titleMaxLines = 3,
            subtitleMaxLines = 2,
            onClick = { expanded = !expanded },
            leading = { IconTile(entry.kind.icon()) },
        )
        AnimatedVisibility(expanded) {
            // The full record, wrapped so nothing is hidden past the card's edge.
            SupportingText(
                entry.text.trimEnd().take(6_000),
                Modifier.fillMaxWidth().padding(start = Insets.iconRow, end = Spacing.lg, bottom = Spacing.md),
                style = LocusType.mono,
            )
        }
    }
}

/** What kind of problem an entry is, in words, under its title. */
@Composable
private fun DiagnosticKind.words() = stringResource(
    when (this) {
        DiagnosticKind.CRASH -> R.string.settings_diagnostics_kind_crash
        DiagnosticKind.EXIT -> R.string.settings_diagnostics_kind_exit
        DiagnosticKind.ERROR -> R.string.settings_diagnostics_kind_error
        DiagnosticKind.STORAGE -> R.string.settings_diagnostics_kind_storage
    },
)

private fun DiagnosticKind.icon() = when (this) {
    DiagnosticKind.CRASH -> LocusIcons.Alert
    DiagnosticKind.EXIT -> LocusIcons.Close
    DiagnosticKind.ERROR -> LocusIcons.Info
    DiagnosticKind.STORAGE -> LocusIcons.Folder
}

/**
 * Today's screen-off (wake-lock) time and its limit, both in whole minutes, for "42 min of 90 min". The limit is the longer
 * one where the user allowed it: in Settings ([longRuns]), or for a run, which shows in more than the usual limit used.
 */
internal fun wakeBudgetMinutes(usedMs: Long, longRuns: Boolean = false): Pair<Int, Int> {
    val limit = if (longRuns || usedMs > WakeLockBudget.DAILY_BUDGET_MS) WakeLockBudget.LONG_BUDGET_MS else WakeLockBudget.DAILY_BUDGET_MS
    return (usedMs.coerceAtLeast(0) / MS_PER_MINUTE).toInt() to (limit / MS_PER_MINUTE).toInt()
}

private const val MS_PER_MINUTE = 60_000L
