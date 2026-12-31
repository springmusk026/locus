package dev.locus.core.data.repository

import dev.locus.core.data.ssh.SshMachines
import javax.inject.Inject

/**
 * The machines in Settings → SSH machines, with their credentials from the vault. A class of its own, not
 * [SettingsRepository] itself: a module that uses the settings would then have to know [SshMachines] too.
 */
class SavedSshMachines @Inject constructor(private val settings: SettingsRepository) : SshMachines {
    override suspend fun hosts() = settings.current().sshHosts
    override suspend fun credentials(id: String) = settings.sshCredentials(id)
}
