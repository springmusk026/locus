package dev.locus.core.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import dev.locus.core.model.CloudSecrets
import dev.locus.core.model.RequestFieldValues
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * API keys and other credentials. The backing file is encrypted with AES-256-GCM through Tink; the
 * Tink keyset is itself wrapped by a key in the Android Keystore that never leaves secure hardware.
 * Secrets are read only at the moment a request is built and are never put into prompts.
 *
 * The constructor is public so unit tests can back the store with an in-memory DataStore (and a
 * plain-JSON file format); in the app only Hilt creates it, with the encrypted store and format.
 */
@Singleton
class SecretStore @Inject constructor(
    @param:Secrets private val store: DataStore<Map<String, String>>,
    /** The vault file's format; in the app, the same Tink AEAD serializer [store] reads and writes with. */
    @param:Secrets private val fileFormat: Serializer<Map<String, String>> = secretsJson(),
    /**
     * Whether the vault's key is open. While it isn't (an unusable Keystore key, before the first
     * unlock), reads and writes throw [VaultUnavailableException] and nothing touches the file.
     */
    private val vault: VaultAccess = VaultAccess.AlwaysOpen,
) {
    /** The vault key's state, for the reset sheet. */
    val vaultState: StateFlow<VaultState> = vault.state

    /** Opens the vault's key if it isn't open yet; the state it ends in. */
    suspend fun openVault(): VaultState =
        if (vault.state.value == VaultState.Ready) VaultState.Ready else withContext(Dispatchers.IO) { vault.ensureOpen() }

    /** The user's confirmed reset of an unusable vault key; copies of the old keyset and vault are kept. */
    suspend fun resetVault(): VaultState = withContext(Dispatchers.IO) { vault.reset() }

    /** Why saved keys can't be used right now, or null when they can. */
    suspend fun unavailableReason(): String? =
        runCatching { openVault() }.getOrElse { VaultState.Unavailable(it.toString()) }.userMessage()

    /**
     * Opens the vault or throws [VaultUnavailableException]. A save that writes settings and a secret calls it first, so
     * a closed vault stops it before anything is written.
     */
    suspend fun requireOpen() {
        val state = openVault()
        if (state != VaultState.Ready) throw VaultUnavailableException(state.userMessage() ?: "Saved keys aren't open")
    }

    suspend fun get(name: String): String? {
        requireOpen()
        return store.data.first()[name]
    }

    suspend fun put(name: String, value: String?) {
        requireOpen()
        store.updateData { current ->
            if (value.isNullOrEmpty()) current - name else current + (name to value)
        }
    }

    /**
     * Which secrets exist, never their values; for showing "key saved" in the UI. Empty while the
     * vault is closed, and follows it once it opens (after unlock or a reset).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val names: Flow<Set<String>> = flow {
        runCatching { openVault() }
        emitAll(
            vault.state.flatMapLatest { state ->
                if (state != VaultState.Ready) {
                    flowOf(emptySet())
                } else {
                    store.data.map { it.keys }.catch { if (it is VaultUnavailableException) emit(emptySet()) else throw it }
                }
            },
        )
    }.distinctUntilChanged()

    /**
     * [valuesForScrubbing] as the vault changes, for the diagnostics log to scrub entries as they are
     * written. Empty while the vault is closed, and follows it once it opens. Never display, log or send it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val scrubbableValues: Flow<Collection<String>> = flow {
        runCatching { openVault() }
        emitAll(
            vault.state.flatMapLatest { state ->
                if (state != VaultState.Ready) {
                    flowOf(emptyList())
                } else {
                    store.data.map { scrubbable(it) }.catch { if (it is VaultUnavailableException) emit(emptyList()) else throw it }
                }
            },
        )
    }

    /**
     * Every stored value, only so text can be scrubbed of them before it is shown on this phone (the "What was sent"
     * viewer). Never display, log or send what this returns. Empty while the vault is closed, which looks the same as
     * no saved keys: for text that leaves the phone use [valuesOrThrow].
     */
    suspend fun valuesForScrubbing(): Collection<String> =
        // Cancellation is rethrown: a cancelled caller must not carry on as if the vault were closed.
        if (runCatchingCancellable { openVault() }.getOrNull() == VaultState.Ready) scrubbable(store.data.first()) else emptyList()

    /** Every entry whose name starts with [prefix], for the stores that keep several records in the vault (site logins). */
    suspend fun entries(prefix: String): Map<String, String> {
        requireOpen()
        return store.data.first().filterKeys { it.startsWith(prefix) }
    }

    /**
     * The self-test's look at the vault (Settings → About & privacy → Diagnostics → Self-test): opens
     * the Keystore-wrapped key, encrypts and decrypts a probe in memory with the vault's own format,
     * then decrypts the vault file at [file] afresh (the DataStore's copy is cached in memory, so it
     * wouldn't show a file that no longer decrypts). Only counts come back, never a name or value,
     * and nothing is written.
     */
    suspend fun selfCheck(file: File?): VaultCheck = withContext(Dispatchers.IO) {
        val state = runCatchingCancellable { openVault() }.getOrElse { return@withContext VaultCheck(VaultState.Unavailable(it::class.java.simpleName)) }
        if (state != VaultState.Ready) return@withContext VaultCheck(state)
        val probe = mapOf(SELF_CHECK_PROBE to SELF_CHECK_PROBE)
        val roundTrip = runCatchingCancellable {
            val sealed = java.io.ByteArrayOutputStream().also { fileFormat.writeTo(probe, it) }.toByteArray()
            fileFormat.readFrom(sealed.inputStream()) == probe
        }
        if (roundTrip.getOrNull() != true) {
            val why = roundTrip.exceptionOrNull()?.let { it::class.java.simpleName } ?: "the probe read back differently"
            return@withContext VaultCheck(state, problem = "The vault's key couldn't encrypt and decrypt a test value ($why).")
        }
        if (file == null || !file.isFile) return@withContext VaultCheck(state, entries = 0)
        runCatchingCancellable { file.inputStream().use { fileFormat.readFrom(it) }.size }.fold(
            onSuccess = { VaultCheck(state, entries = it) },
            onFailure = { VaultCheck(state, problem = "The saved-keys file doesn't decrypt with the current key (${it::class.java.simpleName}).") },
        )
    }

    /**
     * Every secret, only for an encrypted backup the user explicitly chose to include the vault in
     * (Settings → Backup). The values go straight into the password-encrypted stream, never to disk.
     */
    suspend fun exportAll(): Map<String, String> {
        requireOpen()
        return store.data.first()
    }

    /**
     * Writes [secrets] to [target] as a complete vault file, in exactly the format the vault reads its
     * own file with (in the app: the same Tink keyset and the same associated data), then reads it
     * back to check. For a restore: the file is staged and swapped in with everything else at the next
     * start, or not at all (docs/design/backup.md, "Applying a restore"). The current vault isn't touched.
     */
    suspend fun writeVaultFile(secrets: Map<String, String>, target: File) {
        val clean = secrets.filter { (name, value) -> name.isNotEmpty() && value.isNotEmpty() }
        target.parentFile?.mkdirs()
        FileOutputStream(target).use { out ->
            fileFormat.writeTo(clean, out)
            out.fd.sync()
        }
        // A staged vault that can't be read back would replace good keys with nothing.
        val back = target.inputStream().use { fileFormat.readFrom(it) }
        check(back == clean) { "The staged vault didn't read back" }
    }

    companion object {
        /**
         * What [valuesForScrubbing] returns for the vault's entries. A saved site login is stored whole (its
         * origin, username and label next to its secrets), and only its password and TOTP secret are secret:
         * scrubbing the record itself would hide every mention of its origin or username. The sites the user
         * said never to offer saving for hold no secret at all. A provider's key ([providerKey]) that is a cloud
         * credential (AWS access keys, a Google service-account key file) gives only its secret parts
         * ([CloudSecrets.secretParts]): a key file's project ID, client email and `googleapis.com` addresses are public,
         * and scrubbing them would hide every mention of them. An added request field ([providerField]) gives the strings
         * in its JSON that could be secret ([RequestFieldValues.secretParts]). Any other entry is scrubbed whole, whatever it looks like.
         */
        internal fun scrubbable(entries: Map<String, String>): Collection<String> = entries.flatMap { (name, value) ->
            when {
                name.startsWith(SITE_LOGIN_PREFIX) -> SiteLoginCodec.decode(value)?.let { listOfNotNull(it.password, it.totpSecret) }.orEmpty()
                name.startsWith(SITE_LOGIN_NEVER_PREFIX) -> emptyList()
                name.startsWith(PROVIDER_FIELD_PREFIX) -> RequestFieldValues.secretParts(value)
                name.startsWith(PROVIDER_KEY_PREFIX) -> CloudSecrets.secretParts(value) ?: listOf(value)
                else -> listOf(value)
            }
        }

        /**
         * A site login the user saved ([dev.locus.core.model.SiteLogin], as JSON), by its id. Outside
         * `connector:`, so no connector can name it, and never resolved by name for any tool: only the
         * browser's login fill reads it, and only for the page's own origin (docs/design/browser.md, "Saved logins").
         */
        fun siteLogin(id: String) = "$SITE_LOGIN_PREFIX$id"
        const val SITE_LOGIN_PREFIX = "site-login:"

        /** A site the user said never to offer saving a login for ("Never for this site"), by origin. */
        fun siteLoginNever(origin: String) = "$SITE_LOGIN_NEVER_PREFIX$origin"
        const val SITE_LOGIN_NEVER_PREFIX = "site-login-never:"

        /** The self-test's in-memory probe; never written to the vault. */
        private const val SELF_CHECK_PROBE = "locus-self-test"

        fun providerKey(providerId: String) = "$PROVIDER_KEY_PREFIX$providerId"
        private const val PROVIDER_KEY_PREFIX = "provider:"

        /**
         * A provider's backup API keys, one per line, tried in turn when a key runs out of quota or is
         * refused (the key pool, docs/design/fallbacks.md). Outside `provider:`, so it never counts as
         * the provider's key, and outside `connector:`, so no connector can name it.
         */
        fun providerBackupKeys(providerId: String) = "$PROVIDER_BACKUP_KEYS_PREFIX$providerId"
        const val PROVIDER_BACKUP_KEYS_PREFIX = "provider-keys:"

        /**
         * The value of one extra header a provider sends (header names are case-insensitive, so the
         * name is lowercased). Outside `provider:` so it never counts as the provider's API key, and
         * outside `connector:` so no connector can name it.
         */
        fun providerHeader(providerId: String, headerName: String) = "$PROVIDER_HEADER_PREFIX$providerId:${headerName.trim().lowercase()}"
        const val PROVIDER_HEADER_PREFIX = "provider-header:"

        /**
         * The value, as JSON, of one field added to a provider's requests ([dev.locus.core.model.RequestFields]);
         * JSON names are case-sensitive, so the name is kept as it is. Outside `provider:` and `connector:` like a header.
         */
        fun providerField(providerId: String, fieldName: String) = "$PROVIDER_FIELD_PREFIX$providerId:$fieldName"
        const val PROVIDER_FIELD_PREFIX = "provider-field:"

        /** What the made-up chat ids in added request fields are derived with (`{chat_id}`); random, one per install. */
        const val REQUEST_FIELD_IDS = "request-field-ids"

        /**
         * The username and password of the proxy at [address] ([dev.locus.core.model.ProxyConfig.address]), as a JSON
         * object {"username","password"}: [scope] is a provider id, or [DEFAULT_PROXY_SCOPE] for the global default
         * proxy. The address is part of the name, so a proxy at another address finds nothing
         * (docs/design/network.md, "A proxy's password belongs to its address").
         */
        fun proxyCredentials(scope: String, address: String) = "${proxyCredentials(scope)}:$address"

        /** The same without an address, as earlier versions saved it; tied to one once by core/data's `ProxyPasswords`. */
        fun proxyCredentials(scope: String) = "$PROXY_PREFIX$scope"
        const val PROXY_PREFIX = "proxy:"
        const val DEFAULT_PROXY_SCOPE = "*default"

        /**
         * The access token of task [taskId]'s ntfy trigger (docs/design/event-triggers.md). Outside
         * `connector:`, so no connector (and so no model) can name it; it goes only to the topic's server.
         */
        fun triggerToken(taskId: String) = "trigger-token:$taskId"

        fun sshPassword(hostId: String) = "ssh:$hostId:password"
        fun sshPrivateKey(hostId: String) = "ssh:$hostId:key"
        fun sshPassphrase(hostId: String) = "ssh:$hostId:passphrase"

        /** Credentials for connectors, referenced by name in connector definitions. */
        fun connectorSecret(name: String) = "connector:$name"

        /**
         * The origins (one per line) the connector key [name] was saved or confirmed for; it is sent
         * nowhere else. Outside `connector:`, so no connector can name or change it.
         */
        fun connectorKeyOrigins(name: String) = "connector-origin:$name"

        /** Set once the keys saved before origins were recorded have been tied to their connectors' addresses. */
        const val CONNECTOR_ORIGINS_MIGRATED = "connector-origin-migrated"

        /**
         * MCP OAuth sessions and client registrations. Deliberately outside `connector:`, which the
         * agent's connectors can name, so a drafted connector can never send these anywhere.
         */
        fun mcpOAuthSession(name: String) = "mcp-oauth:$name"
        fun mcpOAuthClient(issuer: String) = "mcp-oauth-client:$issuer"

        /**
         * A ChatGPT provider's sign-in (tokens) and its account registration (issued client id and
         * identity, kept after signing out), plus this install's agent host id. Outside `connector:`
         * for the same reason as the MCP sessions.
         */
        fun chatGptSession(providerId: String) = "chatgpt-oauth:$providerId"
        fun chatGptAccount(providerId: String) = "chatgpt-oauth-account:$providerId"
        const val CHATGPT_HOST_ID = "chatgpt-oauth-host-id"
        const val CHATGPT_SESSION_PREFIX = "chatgpt-oauth:"
    }
}

/** What [SecretStore.selfCheck] found: the key's [state], how many saved values decrypt, or the [problem]. */
data class VaultCheck(val state: VaultState, val entries: Int? = null, val problem: String? = null)

/** The vault's encoding of a [dev.locus.core.model.SiteLogin]. */
object SiteLoginCodec {
    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    fun encode(login: dev.locus.core.model.SiteLogin): String = json.encodeToString(dev.locus.core.model.SiteLogin.serializer(), login)

    /** The login in [value], or null when it isn't one (a damaged or foreign entry is skipped, never guessed at). */
    fun decode(value: String): dev.locus.core.model.SiteLogin? =
        runCatching { json.decodeFromString(dev.locus.core.model.SiteLogin.serializer(), value) }.getOrNull()
}

/**
 * [SecretStore.valuesForScrubbing] for text that leaves the phone: throws [VaultUnavailableException] when the values
 * can't be read, so "no saved keys" and "can't look" are never taken for each other. Main-safe, but it may wait on the
 * Keystore.
 */
suspend fun SecretStore.valuesOrThrow(): Collection<String> = try {
    SecretStore.scrubbable(entries(prefix = ""))
} catch (e: IOException) {
    throw e as? VaultUnavailableException
        ?: VaultUnavailableException(VaultState.Unavailable(e.toString()).userMessage().orEmpty()).apply { initCause(e) }
}
