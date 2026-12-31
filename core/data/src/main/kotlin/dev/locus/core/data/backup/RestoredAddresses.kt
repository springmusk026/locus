package dev.locus.core.data.backup

import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.SshHost

/**
 * Locus compares a restored address with this phone's (docs/design/backup.md, "Keys and logins stay with their address").
 * One that is new to this [phone] and that it has a key or login for waits for the user: a provider is
 * [ProviderConfig.addressUnconfirmed], and a machine has no trusted host key. One this phone has confirmed is used.
 */
internal class RestoredAddresses(private val phone: ThisPhone) {
    /** [restored], a backup's settings, with every address that has to be checked waiting for the user. */
    fun bind(restored: AppSettings): AppSettings = restored.copy(
        providers = restored.providers.map { bind(it.atSignInAddress()) },
        sshHosts = restored.sshHosts.map(::bind),
    )

    private fun bind(p: ProviderConfig): ProviderConfig =
        if (hasKey(p.id)) p.copy(addressUnconfirmed = p.baseUrl.isNotBlank() && !known(p)) else p

    private fun hasKey(id: String): Boolean {
        val lists = listOf(SecretStore.providerHeader(id, ""), SecretStore.providerField(id, ""))
        return listOf(SecretStore.providerKey(id), SecretStore.providerBackupKeys(id)).any(phone::mayHave) ||
            phone.saved.orEmpty().any { name -> lists.any(name::startsWith) }
    }

    private fun known(p: ProviderConfig): Boolean = phone.settings.providers.any { it.id == p.id && !it.addressUnconfirmed && it.sameAddress(p) }

    /** With the host key this phone has confirmed for it when the backup has none. */
    private fun bind(h: SshHost): SshHost {
        val mine = phone.settings.sshHosts.firstOrNull { it.id == h.id && it.host == h.host && it.port == h.port && it.user == h.user }?.fingerprint.orEmpty()
        return when {
            h.fingerprint.isBlank() -> h.copy(fingerprint = mine)
            h.fingerprint == mine || !hasLogin(h.id) -> h
            else -> h.copy(fingerprint = "")
        }
    }

    private fun hasLogin(id: String): Boolean =
        listOf(SecretStore.sshPassword(id), SecretStore.sshPrivateKey(id), SecretStore.sshPassphrase(id)).any(phone::mayHave)
}
