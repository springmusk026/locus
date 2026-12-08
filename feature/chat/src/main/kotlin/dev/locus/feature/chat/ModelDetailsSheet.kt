package dev.locus.feature.chat

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.KeyValueRow
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SettingsLink
import dev.locus.core.designsystem.Spacing
import dev.locus.core.llm.ModelCapabilities
import dev.locus.core.llm.Support
import dev.locus.core.model.SettingsDestination
import dev.locus.core.ui.providerName

/**
 * A model's details, from its row's long press: its name, provider and raw id (the only place the sheet shows it),
 * its context window and abilities as far as they're known, and how it fits this chat.
 */
@Composable
internal fun ModelDetailsSheet(row: PickerRow, catalogOn: Boolean, onDismiss: () -> Unit) {
    val resources = LocalResources.current
    LocusSheet(title = row.title, subtitle = resources.providerName(row.providerName), onDismiss = onDismiss) {
        LocusCard(contentPadding = PaddingValues(0.dp)) {
            // An on-device model's id is its file's key, which means nothing to a person: its file's details instead.
            val detail = row.detail
            if (detail != null) {
                KeyValueRow(stringResource(R.string.chat_modelsheet_details_file), detail)
            } else {
                KeyValueRow(stringResource(R.string.chat_modelsheet_details_id), row.id, mono = true)
            }
            GroupDivider(inset = Spacing.lg)
            KeyValueRow(
                stringResource(R.string.chat_modelsheet_details_context),
                row.caps.contextWindow?.let(::contextLabel) ?: stringResource(R.string.chat_modelsheet_details_unknown),
                mono = row.caps.contextWindow != null,
            )
            abilities(row.caps).forEach { (label, support) ->
                GroupDivider(inset = Spacing.lg)
                KeyValueRow(stringResource(label), supportText(support))
            }
        }
        val fit = listOfNotNull(cantUseLabel(resources, row.fit), unconfirmedLabel(resources, row.fit))
        fit.forEach { SectionNote(it) }
        if (!catalogOn) SettingsLink(SettingsDestination.Models, hint = stringResource(R.string.chat_modelsheet_details_catalog), beforeOpen = onDismiss)
    }
}

private fun abilities(caps: ModelCapabilities): List<Pair<Int, Support>> = listOf(
    R.string.chat_modelsheet_chip_tools to caps.tools,
    R.string.chat_modelsheet_chip_vision to caps.vision,
    R.string.chat_modelsheet_chip_reasoning to caps.reasoning,
)

@Composable
private fun supportText(support: Support): String = stringResource(
    when (support) {
        Support.YES -> R.string.chat_modelsheet_details_yes
        Support.NO -> R.string.chat_modelsheet_details_no
        Support.UNKNOWN -> R.string.chat_modelsheet_details_unknown
    },
)
