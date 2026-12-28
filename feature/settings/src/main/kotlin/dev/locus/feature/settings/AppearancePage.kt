package dev.locus.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.DynamicColour
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.RadioRow
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Segmented
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.scaledBy
import dev.locus.core.model.AppearanceSettings
import dev.locus.core.model.ThemeMode
import dev.locus.core.model.TranscriptTextSize

@Composable
internal fun AppearanceRoute(onBack: () -> Unit, viewModel: AppearanceViewModel = hiltViewModel()) {
    val appearance by viewModel.appearance.collectAsStateWithLifecycle()
    AppearanceOrLoading(appearance, onBack, viewModel::update)
}

/**
 * The page once the stored choice is known. Until then a delayed [LoadingState], never the defaults, so the
 * controls don't show one value and then move to the real one.
 */
@Composable
internal fun AppearanceOrLoading(
    appearance: AppearanceSettings?,
    onBack: () -> Unit,
    onChange: (transform: (AppearanceSettings) -> AppearanceSettings) -> Unit,
) {
    if (appearance == null) {
        SettingsPageScaffold(stringResource(R.string.settings_appearance_title), onBack) { item { LoadingState(Modifier.fillParentMaxSize()) } }
    } else {
        AppearanceSettingsPage(appearance, onBack, onChange)
    }
}

/**
 * The page. Every change applies at once, through the theme every activity draws in. [dynamicAvailable] is
 * whether the phone has Material You colours (Android 12 and later); below that the switch shows, off and
 * disabled, with why.
 */
@Composable
internal fun AppearanceSettingsPage(
    appearance: AppearanceSettings,
    onBack: () -> Unit,
    onChange: (transform: (AppearanceSettings) -> AppearanceSettings) -> Unit,
    dynamicAvailable: Boolean = DynamicColour.available,
) {
    SettingsPageScaffold(stringResource(R.string.settings_appearance_title), onBack) {
        item { SectionLabel(stringResource(R.string.settings_appearance_theme_section), SectionPadding) }
        item { ThemeChoices(appearance.theme) { mode -> onChange { it.copy(theme = mode) } } }
        item { SectionLabel(stringResource(R.string.settings_appearance_colours_section), SectionPadding) }
        item {
            CardGroup {
                SwitchRow(
                    title = stringResource(R.string.settings_appearance_pure_black_title),
                    checked = appearance.pureBlack,
                    onCheckedChange = { on -> onChange { it.copy(pureBlack = on) } },
                    subtitle = stringResource(R.string.settings_appearance_pure_black_subtitle),
                    icon = LocusIcons.Contrast,
                )
                GroupDivider(inset = Insets.iconRow)
                SwitchRow(
                    title = stringResource(R.string.settings_appearance_dynamic_title),
                    checked = appearance.dynamicColor && dynamicAvailable,
                    onCheckedChange = { on -> onChange { it.copy(dynamicColor = on) } },
                    subtitle = stringResource(if (dynamicAvailable) R.string.settings_appearance_dynamic_subtitle else R.string.settings_appearance_dynamic_unavailable),
                    icon = LocusIcons.Sparkle,
                    enabled = dynamicAvailable,
                )
            }
        }
        item { SectionLabel(stringResource(R.string.settings_appearance_text_section), SectionPadding) }
        item { TextSizeCard(appearance.transcriptText) { size -> onChange { it.copy(transcriptText = size) } } }
        item { SectionNote(stringResource(R.string.settings_appearance_text_note), NotePadding) }
        item { SectionLabel(stringResource(R.string.settings_appearance_start_section), SectionPadding) }
        item {
            CardGroup {
                SwitchRow(
                    title = stringResource(R.string.settings_appearance_start_title),
                    checked = appearance.startInLastChat,
                    onCheckedChange = { on -> onChange { it.copy(startInLastChat = on) } },
                    subtitle = stringResource(R.string.settings_appearance_start_subtitle),
                    icon = LocusIcons.Chats,
                )
            }
        }
        item { SectionNote(stringResource(R.string.settings_appearance_start_note), NotePadding) }
    }
}

@Composable
private fun ThemeChoices(selected: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    CardGroup {
        ThemeMode.entries.forEachIndexed { i, mode ->
            if (i > 0) GroupDivider()
            RadioRow(
                title = themeLabel(mode),
                selected = mode == selected,
                onSelect = { onSelect(mode) },
                subtitle = if (mode == ThemeMode.SYSTEM) stringResource(R.string.settings_appearance_theme_system_subtitle) else null,
                subtitleMaxLines = 2,
                titleMaxLines = 2,
            )
        }
    }
}

/** The four sizes, and a line of chat text at the chosen one so the size can be judged before going back. */
@Composable
private fun TextSizeCard(selected: TranscriptTextSize, onSelect: (TranscriptTextSize) -> Unit) {
    val sizes = TranscriptTextSize.entries
    CardGroup {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            Segmented(
                options = sizes.map { textSizeLabel(it) },
                selected = sizes.indexOf(selected),
                onSelect = { onSelect(sizes[it]) },
                modifier = Modifier.fillMaxWidth(),
            )
            // The transcript's own style at the chosen size, as a reply in a chat shows it.
            Text(stringResource(R.string.settings_appearance_text_preview), style = LocusType.body.scaledBy(selected.scale))
        }
    }
}

@Composable
internal fun themeLabel(mode: ThemeMode): String = stringResource(
    when (mode) {
        ThemeMode.SYSTEM -> R.string.settings_appearance_theme_system
        ThemeMode.LIGHT -> R.string.settings_appearance_theme_light
        ThemeMode.DARK -> R.string.settings_appearance_theme_dark
    },
)

@Composable
internal fun textSizeLabel(size: TranscriptTextSize): String = stringResource(
    when (size) {
        TranscriptTextSize.SMALL -> R.string.settings_appearance_text_small
        TranscriptTextSize.DEFAULT -> R.string.settings_appearance_text_default
        TranscriptTextSize.LARGE -> R.string.settings_appearance_text_large
        TranscriptTextSize.LARGER -> R.string.settings_appearance_text_larger
    },
)
