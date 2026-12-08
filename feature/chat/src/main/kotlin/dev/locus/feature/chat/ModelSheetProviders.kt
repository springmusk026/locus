package dev.locus.feature.chat

import android.content.res.Resources
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.locus.core.data.repository.ModelList
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.ui.providerName

/**
 * A provider's group: header (badge, name, how many models it lists, chevron), then, while open, its rows and the
 * list's state.
 */
@Composable
internal fun ProviderCard(
    section: PickerSection,
    provider: ChatProvider,
    open: Boolean,
    canCollapse: Boolean,
    onToggle: () -> Unit,
    row: @Composable (PickerRow) -> Unit,
    searching: Boolean = false,
    onRetry: () -> Unit = {},
) {
    val hideShowLabel = stringResource(if (open) R.string.chat_modelsheet_hide else R.string.chat_modelsheet_show)
    val expandedLabel = stringResource(if (open) R.string.chat_modelsheet_expanded else R.string.chat_modelsheet_collapsed)
    val count = providerCount(LocalResources.current, section)
    LocusCard(Modifier.padding(bottom = Spacing.sm), contentPadding = PaddingValues(0.dp)) {
        Row(
            Modifier.fillMaxWidth()
                .then(
                    if (canCollapse) {
                        Modifier
                            .clickable(onClickLabel = hideShowLabel, onClick = onToggle)
                            .semantics { stateDescription = expandedLabel }
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ProviderBadge(provider.name, provider.baseUrl, provider.onDevice, size = IconSize.tileSmall, model = provider.model)
            Text(
                providerName(provider.name),
                Modifier.weight(1f).padding(start = Spacing.md),
                style = LocusType.rowTitle,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (count != null) {
                SupportingText(
                    count.first.toString(),
                    Modifier.padding(start = Spacing.sm).clearAndSetSemantics { contentDescription = count.second },
                    style = LocusType.mono,
                    maxLines = 1,
                )
            }
            // The row says Show or Hide models to TalkBack (onClickLabel); the chevron shows which way it goes.
            if (canCollapse) {
                Icon(
                    LocusIcons.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.padding(start = Spacing.sm).rotate(if (open) CHEVRON_UP else CHEVRON_DOWN),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (open) {
            section.rows.forEach { r ->
                GroupDivider(inset = 0.dp)
                row(r)
            }
            ProviderCardFooter(section, searching, onRetry)
        }
    }
}

/** Under an open provider's models: the "only the default" hint, and the list's state (loading, failed with Try again, how many more). */
@Composable
private fun ProviderCardFooter(section: PickerSection, searching: Boolean, onRetry: () -> Unit) {
    // Inside the card: the notes take the rows' inset rather than the card's edge.
    val note = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
    Column(Modifier.fillMaxWidth()) {
        if (section.onlyDefault && !searching) SectionNote(stringResource(R.string.chat_modelsheet_only_default), note)
        when (val list = section.list) {
            is ModelList.Failed -> {
                SectionNote(
                    stringResource(if (section.choosing) R.string.chat_modelsheet_load_failed_yours else R.string.chat_modelsheet_load_failed, list.message),
                    Modifier.padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.sm),
                )
                TextButton(onClick = onRetry, modifier = Modifier.padding(start = Spacing.sm)) {
                    Text(stringResource(dev.locus.core.designsystem.R.string.common_try_again))
                }
            }
            null, ModelList.Loading -> SectionNote(stringResource(R.string.chat_modelsheet_loading), note)
            is ModelList.Loaded -> if (section.more > 0) SectionNote(pluralStringResource(R.plurals.chat_modelsheet_more, section.more, section.more), note)
        }
    }
}

/**
 * The provider header's count, once its list has loaded: the figure it shows (the models the sheet lists for it) and
 * what TalkBack reads ("8 of 300 models" while it lists only "your models", else "3 models"). Null before the list loads.
 */
internal fun providerCount(resources: Resources, section: PickerSection): Pair<Int, String>? = providerCount(
    resources,
    section.list,
    section.takeIf { it.choosing }?.let { it.shown to it.total },
)

/** [providerCount] from the list and, while choosing, how many of how many it lists. */
internal fun providerCount(resources: Resources, list: ModelList?, chosen: Pair<Int, Int>?): Pair<Int, String>? {
    if (list !is ModelList.Loaded) return null
    return when {
        chosen != null -> chosen.first to resources.getQuantityString(R.plurals.chat_modelsheet_count_chosen, chosen.second, chosen.first, chosen.second)
        else -> list.models.size to resources.getQuantityString(R.plurals.chat_modelsheet_count, list.models.size, list.models.size)
    }
}
