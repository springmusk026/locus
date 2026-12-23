package dev.locus.feature.settings

import dev.locus.core.agent.home.Connector
import dev.locus.core.agent.integrations.Integration
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.data.updates.UpdateAvailability
import dev.locus.core.data.updates.UpdateInfo
import dev.locus.core.designsystem.sortedForDisplay
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProxyMode
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.SshHost
import java.net.URI

/**
 * Everything that can leave the phone with the settings as they are now, and where it goes
 * (docs/design/privacy-map.md). Built from the app's real configuration by [privacyMap]; the page only
 * words it. Nothing here is collected or sent: it's read from settings Locus already keeps.
 */
internal data class PrivacyMap(
    val providers: List<ModelDestination>,
    val helper: HelperDestination,
    /** The AI safety reviewer is on: it runs on the helper model (or each chat's own) and sees the calls it checks. */
    val reviewer: Boolean,
    /** Model details from models.dev are on: Locus downloads its public list. */
    val catalog: Boolean,
    /** The search service `web_search` uses, the first in [Integrations.searchOrder] with a key; null: no web search. */
    val search: Integration?,
    /** Firecrawl's key is saved, so `web_read` sends page addresses to it. */
    val pageReader: Boolean,
    val services: List<ServiceDestination>,
    val channels: List<ChannelDestination>,
    val machines: List<SshHost>,
    /** Names of the user's own coding-agent commands (Coding agents → Custom). */
    val customAgents: List<String>,
    val updates: UpdatesDestination?,
    /** Where Report on a reply sends (`-Plocus.reportUrl`); null when this build sends no reports. */
    val reports: String? = null,
    /** The provider that reads replies aloud (Settings → Voice), or null: the phone's voice does. */
    val voice: ProviderConfig? = null,
)

/** A model provider: [host] is null for one that runs on this phone. [proxy] is "host:port" when its requests go through one. */
internal data class ModelDestination(
    val config: ProviderConfig,
    val host: String?,
    val isDefault: Boolean,
    val proxy: String? = null,
    /** In the backup models list, so a chat can be sent here when its own model fails. */
    val fallback: Boolean = false,
    /** Projects and chats that use backups less or not at all ([BackupScopes]); empty unless [fallback]. */
    val backupScopes: BackupScopes = BackupScopes(),
    /**
     * Usage & limits reads this provider's balance from its documented endpoint, with its key, on its own host
     * (docs/design/usage-limits.md): when that page opens (at most every 15 minutes) and on its Refresh.
     */
    val balance: Boolean = false,
    /** The helper model's provider (titles, follow-ups, summaries, helpers, the reviewer). */
    val helper: Boolean = false,
)

/** Where titles, follow-up suggestions, summaries and helpers go. */
internal sealed interface HelperDestination {
    data class Provider(val name: String, val host: String?) : HelperDestination
    /** A cheaper model of each chat's own provider. */
    data object Automatic : HelperDestination
    /** Each chat's own model. */
    data object ChatModel : HelperDestination
}

/** A built-in integration with a key, or a connector from Library → Connectors. */
internal data class ServiceDestination(val id: String, val name: String, val host: String?, val kind: Kind) {
    enum class Kind {
        /** A built-in integration (Settings → Integrations); [id] is the integration's. */
        Integration,

        /** A connector to a server ([host]). */
        Connector,

        /** An MCP server run as a program inside Locus's Linux on this phone. */
        LocalConnector,
    }
}

/** A channel that reaches the user (or a mailbox the agent uses). [host] null: the address is kept secret (ntfy's topic URL). */
internal data class ChannelDestination(
    val integration: Integration,
    val host: String?,
    /** Telegram: approval requests are sent there too. */
    val approvals: Boolean = false,
    /** Telegram: remote mode is on, so chats go both ways. */
    val remote: Boolean = false,
)

internal enum class UpdatesDestination {
    /** About once a day, and on Check now. */
    Daily,

    /** Only on Check now (debug builds). */
    Manual,

    /** Turned off. */
    Off,

    /** The build has no update check (F-Droid, IzzyOnDroid). */
    NotInBuild,

    /** The store that installed Locus updates it. */
    Store,

    /** The Play build installed from Play: Locus asks the Play Store app on the phone (docs/design/updates.md, "Play build"). */
    PlayInApp,
}

/** What [privacyMap] reads besides [AppSettings]: values kept in the vault or the agent's home, read on IO. */
internal data class PrivacyExtras(
    val connectors: List<Connector> = emptyList(),
    /** The mailbox's incoming and outgoing servers, when one is saved. */
    val emailHosts: List<String> = emptyList(),
    /** Gotify, Matrix and webhook addresses, by integration id. */
    val channelUrls: Map<String, String> = emptyMap(),
)

/** The integrations that reach the user or hold a mailbox, in the order the page lists them. */
internal val CHANNELS = listOf(Integrations.telegram, Integrations.ntfy, Integrations.gotify, Integrations.matrix, Integrations.webhook, Integrations.email)

/**
 * The map for [settings]. [keyed] says which integrations are set up (their key is saved, or Telegram is
 * connected); [now] decides whether Telegram's remote mode is still on.
 */
internal fun privacyMap(
    settings: AppSettings,
    keyed: (Integration) -> Boolean,
    extras: PrivacyExtras,
    updates: UpdateInfo?,
    now: Long,
    /** The report endpoint's host, when this build sends reports. */
    reportHost: String? = null,
    /** Google Play's in-app updates run (the Play build, installed from Play). */
    playUpdates: Boolean = false,
): PrivacyMap = PrivacyMap(
    providers = modelDestinations(settings),
    helper = helperDestination(settings),
    reviewer = settings.reviewerMode != ReviewerMode.OFF,
    catalog = settings.modelCatalog,
    search = Integrations.searchOrder.firstOrNull(keyed),
    pageReader = keyed(Integrations.firecrawl),
    services = serviceDestinations(keyed, extras.connectors),
    channels = channelDestinations(settings, keyed, extras, now),
    machines = settings.sshHosts,
    customAgents = settings.customAgents.map { it.name },
    updates = if (playUpdates) UpdatesDestination.PlayInApp else updates?.let(::updatesDestination),
    reports = reportHost,
    voice = settings.voice.own.takeIf { it.ready }?.providerIn(settings.providers),
)

/** Every provider, the default first, then as Settings → Models lists them. */
private fun modelDestinations(settings: AppSettings): List<ModelDestination> {
    val fallbackIds = settings.fallbackModels.map { it.providerId }.toSet()
    val scopes = BackupScopes.of(settings)
    val defaultProxy = settings.network.proxy?.takeIf { it.isValid }
    return settings.providers.map { p ->
        val proxy = when (p.network.proxyMode) {
            ProxyMode.DEFAULT -> defaultProxy
            ProxyMode.CUSTOM -> p.network.proxy?.takeIf { it.isValid }
            ProxyMode.DIRECT -> null
        }
        ModelDestination(
            config = p,
            host = providerHost(p),
            isDefault = p.id == settings.defaultProviderId,
            // A model on the phone sends nothing, so nothing goes through a proxy.
            proxy = proxy?.takeIf { p.format != ApiFormat.ON_DEVICE }?.let { "${it.host}:${it.port}" },
            fallback = p.id in fallbackIds,
            backupScopes = if (p.id in fallbackIds) scopes else BackupScopes(),
            helper = p.id == settings.helperProviderId,
            balance = dev.locus.core.data.usage.BalanceSource.of(p) != null,
        )
    }.sortedByDescending { it.isDefault }
}

private fun helperDestination(settings: AppSettings): HelperDestination {
    val provider = settings.providers.firstOrNull { it.id == settings.helperProviderId }
    return when {
        provider != null -> HelperDestination.Provider(provider.name, providerHost(provider))
        settings.helperAutomatic -> HelperDestination.Automatic
        else -> HelperDestination.ChatModel
    }
}

/** Built-in integrations with a key (search and channels have their own sections), then connectors by name. */
private fun serviceDestinations(keyed: (Integration) -> Boolean, connectors: List<Connector>): List<ServiceDestination> {
    val elsewhere = (CHANNELS + Integrations.searchOrder).map { it.id }.toSet()
    val builtIns = Integrations.all.filter { it.id !in elsewhere && keyed(it) }
        .map { ServiceDestination(it.id, it.name, it.host, ServiceDestination.Kind.Integration) }
    return builtIns + connectors.sortedForDisplay { it.name }.map { c ->
        if (c.local != null) ServiceDestination(c.id, c.name, null, ServiceDestination.Kind.LocalConnector)
        else ServiceDestination(c.id, c.name, hostOf(c.baseUrl), ServiceDestination.Kind.Connector)
    }
}

private fun channelDestinations(settings: AppSettings, keyed: (Integration) -> Boolean, extras: PrivacyExtras, now: Long): List<ChannelDestination> {
    val remote = settings.telegramRemote
    return CHANNELS.filter(keyed).map { c ->
        when (c.id) {
            Integrations.telegram.id -> ChannelDestination(c, c.host, approvals = remote.approvals, remote = remote.inbound && remote.until > now)
            Integrations.email.id -> ChannelDestination(c, extras.emailHosts.distinct().joinToString(", ").ifEmpty { null })
            else -> ChannelDestination(c, c.host ?: extras.channelUrls[c.id]?.let(::hostOf))
        }
    }
}

internal fun updatesDestination(info: UpdateInfo): UpdatesDestination = when (info.availability) {
    UpdateAvailability.DisabledInBuild -> UpdatesDestination.NotInBuild
    is UpdateAvailability.FromStore -> UpdatesDestination.Store
    UpdateAvailability.DebugBuild -> UpdatesDestination.Manual
    UpdateAvailability.Available -> if (info.enabled) UpdatesDestination.Daily else UpdatesDestination.Off
}

/** Where a provider's requests go; null for a model on this phone. */
internal fun providerHost(p: ProviderConfig): String? = if (p.format == ApiFormat.ON_DEVICE) null else hostOf(p.baseUrl)

/** "api.example.com", with the port when it isn't the scheme's own ("192.168.1.20:11434"); null for no address. */
internal fun hostOf(url: String): String? {
    val uri = url.trim().takeIf { it.isNotEmpty() }?.let { runCatching { URI(it) }.getOrNull() }
    val host = uri?.host ?: return null
    val defaultPort = when (uri.scheme?.lowercase()) {
        "https" -> HTTPS_PORT
        "http" -> HTTP_PORT
        else -> -1
    }
    return if (uri.port == -1 || uri.port == defaultPort) host else "$host:${uri.port}"
}

private const val HTTPS_PORT = 443
private const val HTTP_PORT = 80

/** Where each row of the privacy map leads: the control that changes what it says. */
internal class PrivacyNavigation(
    /** A page inside Settings. */
    val page: (SettingsPage) -> Unit = {},
    /** Library → Connectors. */
    val connectors: () -> Unit = {},
    /** Coding agents. */
    val agents: () -> Unit = {},
    /** Activity, the log of every action. */
    val activity: () -> Unit = {},
)
