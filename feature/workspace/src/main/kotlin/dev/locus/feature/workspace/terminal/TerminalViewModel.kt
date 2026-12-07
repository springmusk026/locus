package dev.locus.feature.workspace.terminal

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.designsystem.UiText
import dev.locus.core.linux.LinuxNotInstalledException
import dev.locus.feature.workspace.R
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.linux.engineText
import dev.locus.feature.workspace.linux.toUiText
import dev.locus.core.terminal.TerminalSessions
import dev.locus.core.terminal.TerminalTab
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The Terminal screen. The sessions live in [TerminalSessions] (app-wide), not here, so they keep
 * running when this screen closes; this ViewModel only drives the tabs.
 */
@HiltViewModel
class TerminalViewModel @Inject constructor(val sessions: TerminalSessions) : ViewModel() {
    val tabs: StateFlow<List<TerminalTab>> = sessions.tabs
    val selected: StateFlow<Int?> = sessions.selected
    val fontSize: StateFlow<Int> = sessions.fontSize
    val linuxStatus: StateFlow<LinuxStatus> = sessions.linuxStatus

    private val _message = MutableStateFlow<UiText?>(null)
    val message: StateFlow<UiText?> = _message.asStateFlow()

    private var opening = false

    /** Opens the first tab when the screen opens with none (and Linux is installed). */
    fun openIfNone() {
        if (tabs.value.isEmpty() && linuxStatus.value == LinuxStatus.Ready) open()
    }

    /** Opens a tab; with [input], that command is typed into it once the shell starts (an agent's sign-in). */
    fun open(input: String? = null) {
        if (opening) return
        opening = true
        viewModelScope.launch {
            try {
                sessions.open(input)
            } catch (e: LinuxNotInstalledException) {
                _message.value = if (e.unavailableReason != null) e.text.toUiText() else UiText.Res(R.string.workspace_terminal_install_first, UiText.Res(dev.locus.core.linux.R.string.linux_install_path))
            } catch (e: IllegalStateException) {
                _message.value = e.engineText().toUiText()
            } finally {
                opening = false
            }
        }
    }

    fun select(id: Int) = sessions.select(id)
    fun close(id: Int) = sessions.close(id)
    fun setFontSize(sp: Int) = sessions.setFontSize(sp)
    fun messageShown() { _message.value = null }
}
