package dev.locus.feature.analytics.limits

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.usage.LimitHeadline
import dev.locus.core.data.usage.UsageLimitsReport
import dev.locus.core.data.usage.UsageLimitsRepository
import dev.locus.core.data.usage.limitHeadline
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Usage & limits as the screen shows it: [report] null while it loads, and the tightest limit in it ([headline]). */
data class UsageLimitsUiState(val report: UsageLimitsReport? = null, val headline: LimitHeadline? = null, val now: Long = 0L) {
    /** Something is being read: a balance or an agent's plan. */
    val refreshing: Boolean get() = report?.let { r ->
        r.providers.any { (it.balance as? dev.locus.core.data.usage.BalanceView.Known)?.state?.checking == true } || r.agents.any { it.quota?.checking == true }
    } ?: false
}

/**
 * Usage & limits (docs/design/usage-limits.md). Opening it reads balances older than 15 minutes and agents' plans as
 * often as each allows; Refresh reads them all now. Nothing runs while it's closed. [chatAgent]: the coding agent whose
 * chat opened it, listed even with nothing known of its plan.
 */
@HiltViewModel(assistedFactory = UsageLimitsViewModel.Factory::class)
class UsageLimitsViewModel @AssistedInject constructor(
    @Assisted chatAgent: String?,
    private val repository: UsageLimitsRepository,
) : ViewModel() {
    /** "Resets 9:33", "has reset" and a reached limit follow the clock while the screen is open: once a minute. */
    private val minutes = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(TICK_MS)
        }
    }

    val uiState: StateFlow<UsageLimitsUiState> = combine(repository.report(chatAgent), minutes) { r, now -> UsageLimitsUiState(r, limitHeadline(r.providers, r.agents, now), now) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MS), UsageLimitsUiState())

    init {
        viewModelScope.launch { repository.opened() }
    }

    fun refresh() {
        viewModelScope.launch { repository.refresh() }
    }

    @AssistedFactory
    interface Factory {
        fun create(chatAgent: String?): UsageLimitsViewModel
    }

    private companion object {
        const val STOP_MS = 5_000L
        const val TICK_MS = 60_000L
    }
}
