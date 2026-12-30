package dev.locus.core.data.network

import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.VaultState
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProxyConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A proxy's saved password belongs to the address it was saved for ([ProxyConfig.address]: protocol, host and port) and is
 * read for that address only (docs/design/network.md, "A proxy's password belongs to its address"). A proxy moved to
 * another address, by the user or by a restored backup, has none until the user enters it again. One password per
 * scope: a provider's own proxy by its id, or [SecretStore.DEFAULT_PROXY_SCOPE].
 */
internal object ProxyPasswords {
    private val binding = Mutex()

    /** The credentials saved for [proxy] in [scope], or null. [settings] as they are now, for [bind]. */
    suspend fun read(secrets: SecretStore, settings: AppSettings, scope: String, proxy: ProxyConfig): ProxyCredentials? {
        bind(secrets, settings)
        return ProviderHttpClients.readProxyCredentials(secrets.get(SecretStore.proxyCredentials(scope, proxy.address)))
    }

    /** Saves [credentials] for [proxy], in place of [scope]'s earlier ones; two empty strings only remove those. */
    suspend fun save(secrets: SecretStore, scope: String, proxy: ProxyConfig, credentials: Pair<String, String>) {
        forget(secrets, scope)
        val (user, password) = credentials
        if (user.isEmpty() && password.isEmpty()) return
        secrets.put(SecretStore.proxyCredentials(scope, proxy.address), ProviderHttpClients.writeProxyCredentials(user, password))
    }

    /** Removes what is saved for [scope], whatever its address, except for the address of [keep]. */
    suspend fun forget(secrets: SecretStore, scope: String, keep: ProxyConfig? = null) {
        val name = SecretStore.proxyCredentials(scope)
        val kept = keep?.let { SecretStore.proxyCredentials(scope, it.address) }
        secrets.entries(name).keys.filter { it != kept && (it == name || it.startsWith("$name:")) }.forEach { secrets.put(it, null) }
    }

    /** Whether a save that turns the signed-in proxy [before] into [after] (null: none) needs the vault: it is removed or at another address. */
    fun moves(before: ProxyConfig?, after: ProxyConfig?): Boolean = before != null && before.address != after?.address

    /**
     * Ties each password saved without an address to the proxy [settings] have for its scope, once: the entry gets the
     * address in its name. One with no such proxy is deleted. Runs at start, before a proxy is saved or used, and when a
     * backup is opened for a restore. With the vault closed, or while the proxies set can't be known
     * ([AppSettings.endpointsUnchecked]), it does nothing and returns false.
     */
    suspend fun bind(secrets: SecretStore, settings: AppSettings): Boolean = binding.withLock {
        if (settings.endpointsUnchecked || secrets.openVault() != VaultState.Ready) return@withLock false
        val unbound = secrets.entries(SecretStore.PROXY_PREFIX).filterKeys { ':' !in it.removePrefix(SecretStore.PROXY_PREFIX) }
        for ((name, value) in unbound) {
            val scope = name.removePrefix(SecretStore.PROXY_PREFIX)
            signedInProxy(settings, scope)?.let { secrets.put(SecretStore.proxyCredentials(scope, it.address), value) }
            secrets.put(name, null)
        }
        true
    }

    private fun signedInProxy(settings: AppSettings, scope: String): ProxyConfig? =
        if (scope == SecretStore.DEFAULT_PROXY_SCOPE) {
            settings.network.proxy?.takeIf { it.hasCredentials }
        } else {
            settings.providers.firstOrNull { it.id == scope }?.let { NetworkSecretEdits.signedInProxy(it.network) }
        }
}

/**
 * These settings with no sign-in for any proxy: what a restore brings while a password on this phone can't be
 * tied to its address yet ([ProxyPasswords.bind]), so it isn't tied to the backup's proxy later.
 */
internal fun AppSettings.withoutProxySignIns(): AppSettings = copy(
    network = network.copy(proxy = network.proxy?.copy(hasCredentials = false)),
    providers = providers.map { p -> p.copy(network = p.network.copy(proxy = p.network.proxy?.copy(hasCredentials = false))) },
)
