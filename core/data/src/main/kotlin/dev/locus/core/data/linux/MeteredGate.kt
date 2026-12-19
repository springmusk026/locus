package dev.locus.core.data.linux

import dev.locus.core.data.network.NetworkMetering
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What a Linux download on a metered network would fetch, for the sheet that asks first: an update to
 * a newer Alpine, a reinstall, or only packages; [packages] apk packages and [agents] coding agents
 * installed again.
 */
data class MeteredDownload(val kind: Kind, val packages: Int, val agents: Int = 0) {
    enum class Kind { Update, Reinstall, Packages }
}

/**
 * Asks before Linux downloads packages again on a metered connection (docs/design/linux-setup.md,
 * "Updates keep your home"): Update, Reinstall, Finish, Try again and the packages screen's Reinstall.
 * On an unmetered network (or offline) [run] goes ahead at once. It sits in front of
 * [LinuxConsentGate], which still asks for the install notice.
 */
class MeteredGate(private val metering: NetworkMetering) {
    private val _asking = MutableStateFlow<MeteredDownload?>(null)

    /** The question on screen, or null. */
    val asking: StateFlow<MeteredDownload?> = _asking.asStateFlow()

    private var pending: (() -> Unit)? = null

    /** The network costs per byte now, so [run] would ask. */
    fun isMetered(): Boolean = metering.isMetered()

    /** Runs [download] now when the network isn't metered, or asks first with [ask]. */
    fun run(ask: MeteredDownload, download: () -> Unit) {
        if (!metering.isMetered()) {
            download()
            return
        }
        pending = download
        _asking.value = ask
    }

    /** Continue: the download goes ahead over the metered network. */
    fun accept() {
        val download = pending ?: return
        pending = null
        _asking.value = null
        download()
    }

    /** Not now: nothing is downloaded. */
    fun dismiss() {
        pending = null
        _asking.value = null
    }
}
