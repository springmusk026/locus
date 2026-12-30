package dev.locus.feature.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.ChoiceRow
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.IconShape
import dev.locus.core.designsystem.JoinedPiece
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SearchField
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.joinedItems
import dev.locus.core.designsystem.onContainer
import dev.locus.core.model.AppearanceSettings
import dev.locus.core.model.ThemeMode

/** The hub's lists under the model and the theme, each with the shape its icons sit in. */
private enum class HubGroup(val title: Int, val shape: IconShape, vararg val pages: SettingsPage) {
    HowItWorks(
        R.string.settings_hub_section_how_it_works, IconShape.Cookie6,
        SettingsPage.Models, SettingsPage.Agent, SettingsPage.Permissions, SettingsPage.Voice, SettingsPage.Battery, SettingsPage.Phone,
    ),
    Connections(R.string.settings_hub_section_connections, IconShape.Clover, SettingsPage.Integrations, SettingsPage.Ssh, SettingsPage.Logins),
    ThisApp(R.string.settings_hub_section_this_app, IconShape.Sunny, SettingsPage.Appearance, SettingsPage.Backup, SettingsPage.About),
}

/**
 * The top of Settings: search, the model new chats use, the theme, and a row per page. A row says what is set; in a state's
 * colour, and first, only what needs the user or runs right now.
 */
@Composable
internal fun SettingsHub(
    state: SettingsUiState,
    onBack: () -> Unit,
    onOpen: (SettingsPage) -> Unit,
    actions: HubActions = HubActions(),
    /** What is searched for: the screen's, so that back from a hit is back at what was found. */
    query: String = "",
    onQuery: (String) -> Unit = {},
    /** Null until it's read: the choice waits rather than showing one that then moves. */
    appearance: AppearanceSettings? = null,
    /** What this build or phone doesn't have, so search doesn't find it. */
    notHere: Set<Setting> = emptySet(),
) {
    var changingModel by rememberSaveable { mutableStateOf(false) }
    val res = LocalResources.current
    val search = remember(res, state, notHere) { lazy { SettingsSearch(settingEntries(res, state, notHere)) } }
    val found = remember(search, query) { if (query.isBlank()) null else search.value.find(query) }
    val list = rememberLazyListState()

    SettingsPageScaffold(stringResource(R.string.settings_hub_title), onBack, list) {
        item(key = "search") {
            SearchField(query, onQuery, stringResource(R.string.settings_search_hint), Modifier.padding(bottom = Spacing.lg))
        }
        if (found != null) {
            foundSettings(found, actions.onFound)
        } else {
            item(key = "model") {
                DefaultModelCard(state, onChange = { changingModel = true }, onProvider = actions.onProvider)
            }
            item(key = "theme") {
                SectionLabel(stringResource(R.string.settings_appearance_theme_section), large = true)
                ThemeChoice(appearance?.theme, actions.onTheme)
            }
            HubGroup.entries.forEach { hubGroup(it, state, appearance?.theme, onOpen) }
        }
    }

    SheetWhen(changingModel) {
        DefaultModelSheet(
            state,
            onListModels = actions.onListModels,
            onSave = { id, model, window, done -> actions.onDefaultModel(id, model, window) { problem -> if (problem == null) changingModel = false else done(problem) } },
            onDismiss = { changingModel = false },
        )
    }
}

private fun LazyListScope.hubGroup(group: HubGroup, state: SettingsUiState, theme: ThemeMode?, onOpen: (SettingsPage) -> Unit) {
    item(key = group.name) { SectionLabel(stringResource(group.title), large = true) }
    group.pages.forEachIndexed { i, page ->
        item(key = page.name, contentType = "page") {
            JoinedPiece(i, group.pages.size) {
                val line = hubLine(page, state, theme)
                ListRow(
                    title = stringResource(page.title),
                    subtitle = line.text.takeIf { line.tone == Tone.Neutral },
                    // A summary isn't cut at 360dp, and a title isn't cut at a large font.
                    titleMaxLines = 2,
                    subtitleMaxLines = 4,
                    onClick = { onOpen(page) },
                    leading = { ShapedIcon(page.icon, shape = group.shape) },
                    meta = if (line.tone == Tone.Neutral) null else ({ Text(line.text, style = LocusType.rowSupporting, color = line.tone.onContainer()) }), // design-exception: ListRow has no toned subtitle
                    trailing = { RowChevron() },
                    strong = true,
                )
            }
        }
    }
}

/** The theme, in place: System, Light, Dark. Also at the top of its own page. */
@Composable
internal fun ThemeChoice(selected: ThemeMode?, onSelect: (ThemeMode) -> Unit, modifier: Modifier = Modifier) {
    ChoiceRow(
        label = stringResource(R.string.settings_appearance_theme_section),
        choices = ThemeMode.entries.map { themeLabel(it) },
        selected = selected?.let(ThemeMode.entries::indexOf) ?: -1,
        onSelect = { onSelect(ThemeMode.entries[it]) },
        modifier = modifier,
        enabled = selected != null,
    )
}

/** What was found, each with the page it's on, or that there is nothing. */
private fun LazyListScope.foundSettings(found: List<SettingEntry>, onFound: (SettingEntry) -> Unit) {
    if (found.isEmpty()) {
        item(key = "nothing") {
            EmptyState(
                stringResource(R.string.settings_search_none_title), stringResource(R.string.settings_search_none_body),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }, icon = LocusIcons.Search,
            )
        }
        return
    }
    item(key = "count") {
        SupportingText(
            pluralStringResource(R.plurals.settings_search_found, found.size, found.size),
            Modifier.padding(start = Spacing.sm, bottom = Spacing.sm).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    joinedItems(found, key = { "${it.page}/${it.anchor}/${it.title}" }) { hit ->
        ListRow(
            title = hit.title,
            subtitle = if (hit.explained) summaryJoin(hit.about, hit.path) else hit.path.ifEmpty { null },
            titleMaxLines = 3,
            subtitleMaxLines = 3,
            onClick = { onFound(hit) },
            leading = { ShapedIcon(hit.page.icon) },
            trailing = { RowChevron() },
        )
    }
}
