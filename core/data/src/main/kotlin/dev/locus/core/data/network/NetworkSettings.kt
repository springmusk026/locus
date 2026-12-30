package dev.locus.core.data.network

import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.VaultState
import dev.locus.core.model.AppSettings
import dev.locus.core.model.HeaderRules
import dev.locus.core.model.NetworkDefaults
import dev.locus.core.model.ProviderNetwork
import dev.locus.core.model.ProxyConfig
import dev.locus.core.model.ProxyMode
import dev.locus.core.model.RequestFields
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The vault side of a provider's network settings, as edited in the provider editor.
 *
 * [headerValues]: new values by header name; a header listed in the settings but missing here keeps
 * its saved value. [fieldValues]: the same for added request fields, each value as JSON. [proxyCredentials]: null keeps what is saved, a pair replaces it, and two empty
 * strings remove it. [toString] never shows a value.
 */
data class NetworkSecretEdits(
    val headerValues: Map<String, String> = emptyMap(),
    val proxyCredentials: Pair<String, String>? = null,
    val fieldValues: Map<String, String> = emptyMap(),
) {
    override fun toString() = "NetworkSecretEdits(headers=${headerValues.keys}, fields=${fieldValues.keys}, proxyCredentials=${if (proxyCredentials == null) "kept" else "changed"})"

    internal suspend fun apply(secrets: SecretStore, providerId: String, before: ProviderNetwork?, after: ProviderNetwork) {
        val kept = after.headerNames.map { it.lowercase() }.toSet()
        before?.headerNames?.filter { it.lowercase() !in kept }?.forEach { secrets.put(SecretStore.providerHeader(providerId, it), null) }
        for ((name, value) in headerValues) {
            if (name.lowercase() in kept && HeaderRules.checkValue(value) == null) secrets.put(SecretStore.providerHeader(providerId, name), value)
        }
        before?.fieldNames?.filter { it !in after.fieldNames }?.forEach { secrets.put(SecretStore.providerField(providerId, it), null) }
        for ((name, value) in fieldValues) if (name in after.fieldNames) secrets.put(SecretStore.providerField(providerId, name), value)
        val proxy = signedInProxy(after)
        when {
            proxy == null -> if (before != null && signedInProxy(before) != null) ProxyPasswords.forget(secrets, providerId)
            proxyCredentials != null -> ProxyPasswords.save(secrets, providerId, proxy, proxyCredentials)
            before != null && ProxyPasswords.moves(signedInProxy(before), proxy) -> ProxyPasswords.forget(secrets, providerId, keep = proxy)
        }
    }

    /** Whether [apply] with the same [before] and [after] writes to the vault, so a save can open it before anything else. */
    internal fun writesSecrets(before: ProviderNetwork?, after: ProviderNetwork): Boolean =
        headerValues.isNotEmpty() || fieldValues.isNotEmpty() || proxyCredentials != null ||
            before != null && (ProxyPasswords.moves(signedInProxy(before), signedInProxy(after)) || (before.headerNames - after.headerNames.toSet()).isNotEmpty() || (before.fieldNames - after.fieldNames.toSet()).isNotEmpty())

    companion object {
        /** The provider's own proxy, when it takes a sign-in. */
        internal fun signedInProxy(network: ProviderNetwork): ProxyConfig? =
            network.proxy?.takeIf { network.proxyMode == ProxyMode.CUSTOM && it.hasCredentials }

        /** Drops header names that may never be sent, duplicates, and the credential override when unused. */
        fun sanitize(network: ProviderNetwork): ProviderNetwork {
            val names = network.headerNames.map { it.trim() }
                .filter { HeaderRules.usable(it, allowAuthOverride = true) }
                .distinctBy { it.lowercase() }
                .take(HeaderRules.MAX_HEADERS)
            val proxy = network.proxy?.let { it.copy(host = it.host.trim()) }
            return network.copy(
                headerNames = names,
                fieldNames = network.fieldNames.filter { it.isNotEmpty() }.distinct().take(RequestFields.MAX_FIELDS),
                allowAuthOverride = network.allowAuthOverride && names.any(HeaderRules::isCredential),
                proxy = proxy,
                proxyMode = if (network.proxyMode == ProxyMode.CUSTOM && proxy?.isValid != true) ProxyMode.DEFAULT else network.proxyMode,
                certificateIds = network.certificateIds.distinct(),
            )
        }

        /** Removes every network secret of a deleted provider. */
        internal suspend fun forget(secrets: SecretStore, providerId: String) {
            val prefixes = listOf(SecretStore.providerHeader(providerId, ""), SecretStore.providerField(providerId, ""))
            secrets.names.first().filter { name -> prefixes.any(name::startsWith) }.forEach { secrets.put(it, null) }
            ProxyPasswords.forget(secrets, providerId)
        }
    }
}

/**
 * Which network secrets exist, never their values: header names (lowercase) and added request fields by provider id, and
 * the addresses ([ProxyConfig.address]) a proxy password is saved for, by scope (a provider id, or [DEFAULT_SCOPE]).
 */
data class SavedNetworkSecrets(
    val headers: Map<String, Set<String>> = emptyMap(),
    val proxies: Map<String, Set<String>> = emptyMap(),
    val fields: Map<String, Set<String>> = emptyMap(),
) {
    fun hasHeader(providerId: String, name: String) = name.trim().lowercase() in headers[providerId].orEmpty()

    fun hasField(providerId: String, name: String) = name in fields[providerId].orEmpty()

    /** Whether the password for [proxy] is saved: one saved for another address isn't this proxy's. */
    fun hasProxyPassword(scope: String, proxy: ProxyConfig) = proxy.address in proxies[scope].orEmpty()

    companion object {
        const val DEFAULT_SCOPE = SecretStore.DEFAULT_PROXY_SCOPE

        internal fun from(names: Set<String>): SavedNetworkSecrets {
            fun byProvider(prefix: String) = names.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
                .groupBy({ it.substringBefore(':') }, { it.substringAfter(':') })
                .mapValues { it.value.toSet() }
            return SavedNetworkSecrets(
                byProvider(SecretStore.PROVIDER_HEADER_PREFIX),
                byProvider(SecretStore.PROXY_PREFIX),
                byProvider(SecretStore.PROVIDER_FIELD_PREFIX),
            )
        }
    }
}

/** Settings → Network: the default proxy and the imported CA certificates. */
@Singleton
class NetworkSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val store: DataStore<AppSettings>,
    private val secrets: SecretStore,
) {
    val defaults: Flow<NetworkDefaults> = store.data.map { it.network }

    /** Which providers trust each certificate on their own (not counting "all providers"). */
    val providersByCertificate: Flow<Map<String, List<String>>> = store.data.map { s ->
        s.network.certificates.associate { c -> c.id to s.providers.filter { c.id in it.network.certificateIds }.map { it.name } }
    }

    val saved: Flow<SavedNetworkSecrets> = secrets.names.map(SavedNetworkSecrets::from)

    /**
     * [credentials]: null keeps the saved ones while the address stays the same ([ProxyPasswords]); two empty strings
     * remove them. With credentials to write or remove, or a new address for a
     * proxy with a sign-in, and the vault closed, it throws and nothing is changed.
     */
    suspend fun setDefaultProxy(proxy: ProxyConfig?, credentials: Pair<String, String>?) {
        val clean = proxy?.copy(host = proxy.host.trim())?.takeIf { it.isValid }
        val signedIn = clean?.takeIf { it.hasCredentials }
        val before = store.data.first()
        val moves = ProxyPasswords.moves(before.network.proxy?.takeIf { it.hasCredentials }, signedIn)
        if (moves || signedIn != null && credentials != null) secrets.requireOpen()
        ProxyPasswords.bind(secrets, before)
        store.updateData { it.copy(network = it.network.copy(proxy = clean)) }
        when {
            // Nothing was saved with a proxy that had no sign-in, so a closed vault doesn't stop that save.
            signedIn == null -> if (!before.endpointsUnchecked && secrets.openVault() == VaultState.Ready) ProxyPasswords.forget(secrets, SecretStore.DEFAULT_PROXY_SCOPE)
            credentials != null -> ProxyPasswords.save(secrets, SecretStore.DEFAULT_PROXY_SCOPE, signedIn, credentials)
            moves -> ProxyPasswords.forget(secrets, SecretStore.DEFAULT_PROXY_SCOPE, keep = signedIn)
        }
    }

    /**
     * At start, and before a restore can bring other proxies: ties the proxy passwords saved without an address to the
     * proxies set now ([ProxyPasswords.bind]). False when it couldn't: the vault is closed or the settings can't be checked.
     */
    suspend fun bindProxyPasswords(): Boolean = ProxyPasswords.bind(secrets, store.data.first())

    /** Adds the certificates in the file at [uri]; returns how many were new. */
    suspend fun importCertificates(uri: Uri): Int {
        val bytes = withContext(Dispatchers.IO) {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val data = input.readNBytesCompat(Certificates.MAX_FILE_BYTES + 1)
                require(data.size <= Certificates.MAX_FILE_BYTES) { "That file is too large to be a certificate." }
                data
            } ?: throw IllegalArgumentException("Couldn't open that file.")
        }
        return importCertificates(bytes)
    }

    suspend fun importCertificates(bytes: ByteArray): Int {
        val parsed = Certificates.parse(bytes).map(Certificates::toTrusted)
        var added = 0
        store.updateData { s ->
            val known = s.network.certificates.map { it.sha256 }.toSet()
            val fresh = parsed.filter { it.sha256 !in known }.distinctBy { it.sha256 }
            added = fresh.size
            s.copy(network = s.network.copy(certificates = s.network.certificates + fresh))
        }
        return added
    }

    suspend fun setTrustedByAll(id: String, all: Boolean) = store.updateData { s ->
        s.copy(network = s.network.copy(certificates = s.network.certificates.map { if (it.id == id) it.copy(allProviders = all) else it }))
    }

    /** Removes the certificate and every provider's reference to it. */
    suspend fun removeCertificate(id: String) = store.updateData { s ->
        s.copy(
            network = s.network.copy(certificates = s.network.certificates.filterNot { it.id == id }),
            providers = s.providers.map { p -> if (id in p.network.certificateIds) p.copy(network = p.network.copy(certificateIds = p.network.certificateIds - id)) else p },
        )
    }
}

private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (out.size() < limit) {
        val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}
