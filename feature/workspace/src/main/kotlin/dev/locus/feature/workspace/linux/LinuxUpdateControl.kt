package dev.locus.feature.workspace.linux

import dev.locus.core.data.linux.InstallEstimate
import dev.locus.core.data.linux.LinuxConsentGate
import dev.locus.core.data.linux.LinuxSetup
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Linux card's update and reinstall controls (docs/design/linux-setup.md, "Updates keep your
 * home"), for [LinuxViewModel]: the sheet that says what's kept and put back, and the report's Finish
 * and Dismiss. The reinstall itself is [LinuxViewModel.reinstall].
 */
class LinuxUpdateControl internal constructor(
    private val setup: LinuxSetup,
    private val consent: LinuxConsentGate<InstallEstimate>,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
) {
    private val _sheet = MutableStateFlow<UpdateSheet?>(null)

    /** The update or reinstall sheet, while it's open. */
    val sheet: StateFlow<UpdateSheet?> = _sheet.asStateFlow()

    /**
     * Opens the sheet that says what an update ([update]) or reinstall keeps, puts back and backs up,
     * reading it from Linux meanwhile.
     */
    fun ask(update: Boolean) {
        if (setup.state.value.running) return
        _sheet.value = UpdateSheet(update)
        scope.launch {
            val preview = withContext(io) { runCatching { setup.previewUpdate() }.getOrNull() }
            _sheet.update { open -> open?.copy(preview = preview, failed = preview == null) }
        }
    }

    fun close() {
        _sheet.value = null
    }

    /** Puts back what the last update couldn't (offline, stopped); it downloads, so it asks first. */
    fun finish() {
        consent.run(InstallEstimate.of(emptyList(), linuxInstalled = true)) { setup.finishUpdate() }
    }

    /** Forgets the last update's report. */
    fun dismiss() = setup.dismissUpdate()
}
