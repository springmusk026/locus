package dev.locus.feature.settings.ondevice

import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.joinSentences
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SettingsLinkIn
import dev.locus.core.model.SettingsDestination
import dev.locus.core.ondevice.EngineStop
import dev.locus.core.ondevice.ExitCause
import dev.locus.core.ondevice.NativeCrashGuard
import dev.locus.core.ondevice.NativePhase
import dev.locus.core.ondevice.OnDeviceCatalog
import dev.locus.feature.settings.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import dev.locus.core.designsystem.R as DesignR

/**
 * The once-only notice after the on-device engine took Locus down (docs/design/ondevice-crash-guard.md):
 * what stopped, and what Locus did about it. Shown at the next start, over any screen, until dismissed.
 */
@HiltViewModel
class EngineStopNoticeViewModel @Inject constructor(private val guard: NativeCrashGuard) : ViewModel() {
    val notice: StateFlow<EngineStop?> = guard.notice

    init {
        // Reads the marker the last process left, off the main thread; the notice appears once it has.
        viewModelScope.launch(Dispatchers.IO) { guard.recover() }
    }

    fun dismiss() {
        viewModelScope.launch(Dispatchers.IO) { guard.dismissNotice() }
    }
}

/** The app-wide host: nothing unless a stop is waiting to be told. */
@Composable
fun EngineStopNotice(viewModel: EngineStopNoticeViewModel = hiltViewModel()) {
    SheetFor(viewModel.notice.collectAsStateWithLifecycle().value) { EngineStopSheet(it, onDismiss = viewModel::dismiss) }
}

@Composable
internal fun EngineStopSheet(stop: EngineStop, onDismiss: () -> Unit) {
    val message = engineStopMessage(LocalResources.current, stop)
    LocusSheet(
        title = stringResource(R.string.settings_engine_stop_title),
        onDismiss = onDismiss,
        action = stringResource(DesignR.string.common_ok),
        onAction = onDismiss,
    ) {
        Text(message, style = LocusType.rowSupporting)
        // "Try GPU again" lives on the model's page, under On-device models.
        if (stop.gpuTurnedOff) SettingsLinkIn(message, destination = SettingsDestination.OnDeviceModels, beforeOpen = onDismiss)
    }
}

/** "Locus closed while loading Gemma 4 E2B on the GPU: the on-device engine crashed. To keep it from…" */
internal fun engineStopMessage(resources: Resources, stop: EngineStop): String {
    val name = OnDeviceCatalog.models.firstOrNull { it.id == stop.modelId }?.name ?: stop.modelId
    val step = resources.getString(phaseRes(stop.phase), name, stop.backend.name)
    val what = resources.getString(
        when (stop.cause) {
            ExitCause.NATIVE_CRASH -> R.string.settings_engine_stop_crash
            ExitCause.MEMORY -> R.string.settings_engine_stop_memory
            ExitCause.UNKNOWN, ExitCause.NOT_THE_ENGINE -> R.string.settings_engine_stop_unknown
        },
        step,
    )
    val next = when {
        stop.gpuTurnedOff -> resources.getString(R.string.settings_engine_stop_gpu_off, name)
        stop.cause == ExitCause.MEMORY -> null
        else -> resources.getString(R.string.settings_engine_stop_again)
    }
    return resources.joinSentences(listOfNotNull(what, next))
}

@StringRes
private fun phaseRes(phase: NativePhase): Int = when (phase) {
    NativePhase.LOAD -> R.string.settings_engine_stop_phase_load
    NativePhase.GENERATE -> R.string.settings_engine_stop_phase_generate
    NativePhase.CLOSE -> R.string.settings_engine_stop_phase_close
}
