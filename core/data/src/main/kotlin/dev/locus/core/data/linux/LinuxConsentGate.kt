package dev.locus.core.data.linux

import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.model.LinuxConsent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The Linux install notice (docs/design/linux-setup.md, "Consent"), Play's prominent-disclosure pattern:
 * before anything is downloaded, the user reads what comes from where, that nobody reviewed it, and that it
 * runs with Locus's permissions, and taps "I understand, install". Accepted once per notice version
 * ([LinuxConsent.VERSION]); a changed notice asks again. Every install entry point goes through [run]: Linux's own, and coding agents' (which download npm packages).
 */
class LinuxConsentGate<T : Any>(private val settings: SettingsRepository, private val scope: CoroutineScope) {
    private val _asking = MutableStateFlow<T?>(null)

    /**
     * The notice to show, with what this install is ([InstallEstimate] for Linux itself, the agent's id
     * for a coding agent's install); null when none is open.
     */
    val asking: StateFlow<T?> = _asking.asStateFlow()

    private var pending: (() -> Unit)? = null

    /** Runs [install] now when the notice was accepted, or shows the notice and runs it on accept. */
    fun run(ask: T, install: () -> Unit) {
        scope.launch {
            if (LinuxConsent.accepted(settings.settings.first())) {
                install()
            } else {
                pending = install
                _asking.value = ask
            }
        }
    }

    /** "I understand, install": remembered, then the install that asked goes ahead. */
    fun accept() {
        val install = pending ?: return
        pending = null
        _asking.value = null
        scope.launch {
            settings.acceptLinuxConsent()
            install()
        }
    }

    /** "Not now": nothing is downloaded. */
    fun dismiss() {
        pending = null
        _asking.value = null
    }
}
