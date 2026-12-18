package dev.locus.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.auth.ConnectionTestResult
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.linux.EngineText
import dev.locus.core.llm.ConnectionReport
import dev.locus.core.llm.DeviceConditions
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.NetworkKind
import dev.locus.core.model.ProviderConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** One provider's Test connection, as the provider editor shows it. */
sealed interface ConnectionTestState {
    data object Idle : ConnectionTestState

    data object Running : ConnectionTestState

    /** The request went out; [config] is the saved provider it went to, so a later save drops the result. */
    data class Done(val config: ProviderConfig, val report: ConnectionReport) : ConnectionTestState

    /** Nothing was sent: [problem] says why, in the app's language (a key missing, keys locked). */
    data class NotRun(val problem: EngineText) : ConnectionTestState

    /** The test couldn't run at all: [message] is what went wrong, or null when the provider isn't saved any more. */
    data class Failed(val message: String?) : ConnectionTestState
}

/** Every provider's test, by provider id, and whether the phone is offline right now. */
data class ConnectionTests(val runs: Map<String, ConnectionTestState> = emptyMap(), val offline: Boolean = false) {
    fun of(providerId: String): ConnectionTestState = runs[providerId] ?: ConnectionTestState.Idle
}

/** What Test connection can do from the editor: run (or run again) for a saved provider, by id. */
class ConnectionTestActions(val run: (providerId: String) -> Unit = {}) {
    companion object {
        val None = ConnectionTestActions()
    }
}

/** One provider's Test connection as the editor gets it: its state, whether the phone is offline, and Test. */
internal class ConnectionTestUi(val state: ConnectionTestState, val offline: Boolean, val onRun: () -> Unit)

/**
 * Why Test connection can't run for the provider in the editor, or null when it can. It tests what's saved, with the
 * saved key, so a provider not saved yet or with unsaved changes waits for Save.
 */
enum class TestBlock(val textRes: Int) {
    NEW(R.string.settings_models_test_block_new),
    UNSAVED(R.string.settings_models_test_block_unsaved),
    ADDRESS(R.string.settings_models_test_block_address),
    SIGNED_OUT(R.string.settings_models_test_block_signed_out),
    NO_KEY(R.string.settings_models_test_block_no_key),
    OFFLINE(R.string.settings_models_test_block_offline),
    ;

    companion object {
        /** [hasCredential]: the saved key (or the ChatGPT sign-in) is there, or [config] needs none. */
        fun of(config: ProviderConfig, isNew: Boolean, unsaved: Boolean, hasCredential: Boolean, offline: Boolean): TestBlock? = when {
            isNew -> NEW
            unsaved -> UNSAVED
            config.addressUnconfirmed -> ADDRESS
            !hasCredential -> if (config.signsIn) SIGNED_OUT else NO_KEY
            offline -> OFFLINE
            else -> null
        }

        /** Whether the editor offers Test connection at all: not for models on the phone, which have no connection. */
        fun offered(config: ProviderConfig): Boolean = config.format != ApiFormat.ON_DEVICE
    }
}

/**
 * Settings → Models → a provider → Test connection (docs/design/test-connection.md). It always tests the saved
 * provider with its saved key: the editor turns it off for a new provider and while there are unsaved changes. A
 * result lasts until the provider is saved differently, so reopening the sheet shows it; a run carries on if the
 * sheet is closed, and ends with the view model.
 */
@HiltViewModel
class ConnectionTestViewModel @Inject constructor(
    private val settings: SettingsRepository,
    conditions: DeviceConditions,
) : ViewModel() {
    private val runs = MutableStateFlow<Map<String, ConnectionTestState>>(emptyMap())

    val state: StateFlow<ConnectionTests> = combine(runs, conditions.state, settings.settings) { r, device, s ->
        // A result for settings that have changed since (an edit saved, the provider removed) no longer says anything.
        val current = r.filter { (id, run) -> run !is ConnectionTestState.Done || s.providers.firstOrNull { it.id == id } == run.config }
        ConnectionTests(current, offline = device.network == NetworkKind.NONE)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), ConnectionTests())

    val actions = ConnectionTestActions(run = ::run)

    /** Tests saved provider [providerId]; a second tap while it runs does nothing. */
    fun run(providerId: String) {
        if (runs.value[providerId] == ConnectionTestState.Running) return
        runs.update { it + (providerId to ConnectionTestState.Running) }
        viewModelScope.launch {
            val result = test(providerId)
            runs.update { it + (providerId to result) }
        }
    }

    private suspend fun test(providerId: String): ConnectionTestState {
        val config = settings.current().providers.firstOrNull { it.id == providerId && it.format != ApiFormat.ON_DEVICE }
            ?: return ConnectionTestState.Failed(null)
        val outcome = runCatching { settings.testConnection(config) }
        outcome.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        return outcome.fold(
            onSuccess = { r ->
                when (r) {
                    is ConnectionTestResult.Ran -> ConnectionTestState.Done(config, r.report)
                    is ConnectionTestResult.NotRun -> ConnectionTestState.NotRun(r.problem.text)
                }
            },
            onFailure = { ConnectionTestState.Failed(it.message ?: it::class.java.simpleName) },
        )
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
