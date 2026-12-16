package dev.locus.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.data.integrations.EmailSetup
import dev.locus.core.data.integrations.ReachMeChannel
import dev.locus.core.data.integrations.ReachMeSetup
import dev.locus.core.data.integrations.TelegramSetup
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.updates.Updates
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** Settings → About & privacy → Where your data goes: the map, or null while the settings load. */
internal data class PrivacyUiState(val map: PrivacyMap? = null)

/**
 * Reads what [privacyMap] needs from the stores Locus already has: settings, the vault's key names (never
 * values, apart from the addresses the Integrations sheets already show), the agent's connectors and the
 * update setting. It sends nothing and records nothing.
 */
@HiltViewModel
class PrivacyViewModel @Inject constructor(
    settings: SettingsRepository,
    telegram: TelegramSetup,
    updates: Updates,
    private val home: AgentHome,
    private val email: EmailSetup,
    private val reachMe: ReachMeSetup,
    @param:dev.locus.core.data.di.IoDispatcher private val io: CoroutineDispatcher,
    /** Whether this build sends reports, and where. */
    private val store: dev.locus.core.data.store.StoreBuild,
    /** Google Play's in-app updates, when they run (the Play build installed from Play). */
    private val storeUpdates: dev.locus.core.data.updates.StoreUpdateCoordinator,
) : ViewModel() {

    private val extras = MutableStateFlow<PrivacyExtras?>(null)

    internal val uiState: StateFlow<PrivacyUiState> = combine(
        combine(settings.settings, settings.integrationKeys, telegram.connected, ::Triple),
        updates.info.onStart<dev.locus.core.data.updates.UpdateInfo?> { emit(null) },
        extras,
    ) { (s, keys, telegramConnected), info, extra ->
        if (extra == null) return@combine PrivacyUiState()
        val keyed = { i: dev.locus.core.agent.integrations.Integration ->
            if (i.id == Integrations.telegram.id) telegramConnected else i.secret in keys
        }
        PrivacyUiState(privacyMap(s, keyed, extra, info, System.currentTimeMillis(), store.reportHost, playUpdates = storeUpdates.enabled))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PrivacyUiState())

    /**
     * Reads the connectors and the saved addresses again. The page calls it each time it's shown, so a
     * connector added in Library or a channel set up in Integrations is there on the way back.
     */
    fun refresh() = viewModelScope.launch {
        extras.value = withContext(io) {
            PrivacyExtras(
                connectors = runCatching { home.connectors() }.getOrDefault(emptyList()),
                emailHosts = runCatching { email.saved()?.form?.let { listOf(it.imap.host, it.smtp.host) } }.getOrNull()
                    .orEmpty().map { it.trim() }.filter { it.isNotEmpty() },
                channelUrls = ReachMeChannel.entries.mapNotNull { c ->
                    runCatching { reachMe.savedUrl(c) }.getOrNull()?.let { c.integration.id to it }
                }.toMap(),
            )
        }
    }
}
