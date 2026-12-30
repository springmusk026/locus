package dev.locus.feature.library

import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.vector.ImageVector
import dev.locus.core.designsystem.JoinedList
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.repository.TidyAvailability
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.SettingsLink
import dev.locus.core.designsystem.Spacing
import dev.locus.core.model.SettingsDestination

/**
 * What the helper model can do with the notes when asked, last in Library → Memory: [tidy] them once there are any, and
 * suggest some from imported chats once there are those.
 */
@Composable
internal fun MemoryOffers(tidy: Boolean, tidying: MemoryTidyViewModel = hiltViewModel(), suggesting: MemorySuggestViewModel = hiltViewModel()) {
    val tidyAvailability by tidying.availability.collectAsStateWithLifecycle()
    val suggestAvailability by suggesting.availability.collectAsStateWithLifecycle()
    val counts by suggesting.counts.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { tidying.checkAvailability(); suggesting.refresh() }
    val chats = counts?.values?.sum() ?: 0
    if (!tidy && chats == 0) return
    JoinedList(Modifier.padding(top = Spacing.xl), color = MaterialTheme.colorScheme.secondaryContainer) {
        if (tidy) piece { MemoryTidyRow(tidyAvailability, onStart = tidying::start) }
        if (chats > 0) piece { MemorySuggestRow(chats, suggestAvailability, onStart = suggesting::open) }
    }
}

/** One of [MemoryOffers]; when the helper model can't be used, it says why and links to the page that fixes it. */
@Composable
internal fun MemoryOffer(title: String, subtitle: String, icon: ImageVector, availability: TidyAvailability?, onStart: () -> Unit) = Column(Modifier.fillMaxWidth()) {
    ListRow(
        title = title,
        subtitle = when (availability) {
            TidyAvailability.NO_MODEL -> stringResource(R.string.library_tidy_no_model)
            TidyAvailability.HELPER_UNAVAILABLE -> stringResource(R.string.library_tidy_helper_unavailable)
            else -> subtitle
        },
        titleMaxLines = 3,
        subtitleMaxLines = Int.MAX_VALUE,
        onClick = onStart,
        enabled = availability == TidyAvailability.READY,
        leading = { Icon(icon, contentDescription = null) },
    )
    val fix = when (availability) {
        TidyAvailability.NO_MODEL -> SettingsDestination.Models
        TidyAvailability.HELPER_UNAVAILABLE -> SettingsDestination.Extras
        else -> null
    }
    if (fix != null) SettingsLink(fix, Modifier.padding(start = Spacing.lg, bottom = Spacing.xs))
}
