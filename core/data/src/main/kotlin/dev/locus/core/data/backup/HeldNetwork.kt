package dev.locus.core.data.backup

import dev.locus.core.model.AppSettings
import dev.locus.core.model.NetworkDefaults
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderNetwork
import dev.locus.core.model.ProxyMode

/**
 * The network settings of a backup restored without its permissions (docs/design/backup.md, "Permissions in a backup"):
 * requests take the way they take on this phone now ([current]). The proxies are this phone's, and a certificate is
 * trusted where this phone trusts the same one already.
 */
internal class HeldNetwork(private val backup: NetworkDefaults, private val current: AppSettings) {
    /** This phone's default proxy, and the backup's certificates, one for each id. */
    fun defaults(): NetworkDefaults {
        val trusted = current.network.certificates.filter { it.allProviders }.map { it.pem }
        return NetworkDefaults(current.network.proxy, backup.certificates.distinctBy { it.id }.map { it.copy(allProviders = it.allProviders && it.pem in trusted) })
    }

    /** [p]'s own settings: its headers and fields as in the backup, its proxy and certificates as on this phone. */
    fun of(p: ProviderConfig): ProviderNetwork {
        val mine = current.providers.firstOrNull { it.id == p.id }
        return route(p.network, mine?.network).copy(certificateIds = p.network.certificateIds.filter { it in trustedBy(mine, p) })
    }

    private fun route(restored: ProviderNetwork, mine: ProviderNetwork?): ProviderNetwork {
        val defaultProxy = current.network.proxy != null
        val proxied = mine != null && ((mine.proxyMode == ProxyMode.CUSTOM && mine.proxy != null) || (mine.proxyMode == ProxyMode.DEFAULT && defaultProxy))
        return when {
            mine != null && proxied -> restored.copy(proxyMode = mine.proxyMode, proxy = mine.proxy)
            // New here: through this phone's default proxy, when it has one.
            mine == null && defaultProxy && restored.proxyMode == ProxyMode.CUSTOM -> restored.copy(proxyMode = ProxyMode.DEFAULT, proxy = null)
            else -> restored.withoutOwnRoute()
        }
    }

    /** The ids under which the backup has only certificates that [mine] trusts here for the same address. */
    private fun trustedBy(mine: ProviderConfig?, p: ProviderConfig): Set<String> {
        if (mine == null || !mine.sameAddress(p)) return emptySet()
        val pems = current.network.certificates.filter { it.id in mine.network.certificateIds }.map { it.pem }
        return backup.certificates.groupBy { it.id }.filterValues { all -> all.all { it.pem in pems } }.keys
    }
}

/** The whole address counts, not only its host, since one gateway can serve several accounts. */
internal fun ProviderConfig.sameAddress(other: ProviderConfig): Boolean = baseUrl.trimEnd('/') == other.baseUrl.trimEnd('/')
