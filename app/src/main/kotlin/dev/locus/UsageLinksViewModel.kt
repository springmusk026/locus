package dev.locus

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.usage.LimitHeadline
import dev.locus.core.data.usage.UsageLimitsRepository
import dev.locus.core.ui.UsageLinks
import dev.locus.core.ui.UsageTarget
import dev.locus.core.ui.providerName
import dev.locus.feature.analytics.limits.LimitWords
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

/** What the links to Usage & limits say, from readings Locus already has; nothing is read while none shows. */
@HiltViewModel
class UsageLinksViewModel @Inject constructor(private val repository: UsageLimitsRepository) : ViewModel() {
    val headline: Flow<LimitHeadline?> = repository.headline()

    fun nearLimit(providerId: String): Flow<LimitHeadline?> = repository.nearLimit(providerId)
}

/** The app's [UsageLinks]: [open] shows the page, and the limits read in its own words ([LimitWords]). */
@Composable
internal fun rememberUsageLinks(viewModel: UsageLinksViewModel = hiltViewModel(), open: (UsageTarget) -> Unit): UsageLinks {
    val opens by rememberUpdatedState(open)
    return remember(viewModel) {
        UsageLinks(
            open = { opens(it) },
            headline = viewModel.headline,
            nearLimit = viewModel::nearLimit,
            words = { context, limit, now -> LimitWords.headline(context, LimitWords.named(limit) { context.resources.providerName(it) }, now) },
        )
    }
}
