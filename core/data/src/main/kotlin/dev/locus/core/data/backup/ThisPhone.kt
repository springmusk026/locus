package dev.locus.core.data.backup

import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.integrity.PolicyIntegrity
import dev.locus.core.data.mcp.ConnectorKeyOrigins
import dev.locus.core.data.network.NetworkSettingsRepository
import dev.locus.core.data.tasks.TaskRepository
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.VaultState
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ScheduledTask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Provider

/**
 * What this phone has before a restore, for comparing a backup with it (docs/design/backup.md, "Keys and logins stay
 * with their address"): its settings, its active connectors, its tasks and the names in its vault.
 */
internal data class ThisPhone(
    val settings: AppSettings = AppSettings(),
    val connectors: List<Connector> = emptyList(),
    val tasks: List<ScheduledTask> = emptyList(),
    /** The names in its vault; null while they can't be known, which counts as having each. */
    val saved: Set<String>? = emptySet(),
    /** Its vault stays: the backup has no keys. Otherwise the backup's keys and addresses belong together, and nothing is compared. */
    val keepsKeys: Boolean = true,
) {
    /** Whether [name] is, or may be, in the vault that stays. */
    fun mayHave(name: String): Boolean = keepsKeys && (saved == null || name in saved)
}

/** Reads [ThisPhone] for [BackupManager]. */
class ThisPhoneReader @Inject constructor(
    private val secrets: SecretStore,
    private val home: AgentHome,
    private val origins: ConnectorKeyOrigins,
    private val proxies: NetworkSettingsRepository,
    private val integrity: PolicyIntegrity,
    private val tasks: Provider<TaskRepository>,
) {
    /** [NetworkSettingsRepository.bindProxyPasswords]: whether each proxy password has its address. */
    suspend fun bindProxyPasswords(): Boolean = proxies.bindProxyPasswords()

    /** This phone now; [keepsKeys]: the backup being restored has no keys. */
    internal suspend fun read(keepsKeys: Boolean) = ThisPhone(
        settings = integrity.settings(),
        connectors = home.connectors(),
        tasks = tasks.get().tasks.first(),
        saved = if (keepsKeys) savedNames() else emptySet(),
        keepsKeys = keepsKeys,
    )

    /**
     * The names in the vault, once each connector key has its address ([ConnectorKeyOrigins.migrate]): the connectors,
     * and with them the addresses, are the backup's from the next start on. Null when the vault can't be opened or read.
     */
    private suspend fun savedNames(): Set<String>? = try {
        if (secrets.openVault() == VaultState.Ready) {
            origins.migrate()
            secrets.entries("").keys
        } else {
            null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
        null
    }
}
