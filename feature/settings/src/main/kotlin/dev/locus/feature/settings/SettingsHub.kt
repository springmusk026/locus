package dev.locus.feature.settings

import androidx.activity.compose.BackHandler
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.AppLocale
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
import dev.locus.core.designsystem.rememberBefore
import dev.locus.core.designsystem.rememberTypedSecret
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.AppearanceSettings
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.ThemeMode
import dev.locus.core.model.ToolPolicy
import dev.locus.core.ui.providerName

/** What the hub does besides opening a page. */
internal class HubActions(
    /** Opens what a search found, at its place. */
    val onFound: (SettingEntry) -> Unit = {},
    val onTheme: (ThemeMode) -> Unit = {},
    /** Opens a provider that needs something, or the choice of a new one for null. */
    val onProvider: (String?) -> Unit = {},
    val onDefaultModel: SetDefaultModel = { _, _, _, _ -> },
    val onListModels: (ProviderConfig, String?, (Result<List<RemoteModel>>) -> Unit) -> Unit = { _, _, _ -> },
)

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
    /** Null until it's read: the choice waits rather than showing one that then moves. */
    appearance: AppearanceSettings? = null,
    /** What this build or phone doesn't have, so search doesn't find it. */
    notHere: Set<Setting> = emptySet(),
) {
    // In memory only: a search isn't kept anywhere, not even in saved state.
    var query by rememberTypedSecret("settings-search")
    var changingModel by rememberSaveable { mutableStateOf(false) }
    val res = LocalResources.current
    val search = remember(res, state, notHere) { lazy { SettingsSearch(settingEntries(res, state, notHere)) } }
    val found = remember(search, query) { if (query.isBlank()) null else search.value.find(query) }
    val list = rememberLazyListState()
    BackHandler(query.isNotEmpty()) { query = "" }

    SettingsPageScaffold(stringResource(R.string.settings_hub_title), onBack, list) {
        item(key = "search") {
            SearchField(query, { query = it }, stringResource(R.string.settings_search_hint), Modifier.padding(bottom = Spacing.lg))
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
                    meta = if (line.tone == Tone.Neutral) null else ({ Text(line.text, style = LocusType.rowSupporting, color = line.tone.onContainer()) }),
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
            subtitle = hit.path.ifEmpty { null },
            titleMaxLines = 3,
            subtitleMaxLines = 3,
            onClick = { onFound(hit) },
            leading = { ShapedIcon(hit.page.icon) },
            trailing = { RowChevron() },
        )
    }
}

// ---- What the hub's rows say (plain functions so they are easy to test) ----

/** A row's line: a fact ([Tone.Neutral]), something that needs the user ([Tone.Caution]) or that runs right now ([Tone.Live]). */
internal data class HubLine(val text: String, val tone: Tone = Tone.Neutral)

@Composable
private fun hubLine(page: SettingsPage, state: SettingsUiState, theme: ThemeMode?): HubLine {
    // Until the settings are read, one word rather than a guess that then changes.
    if (state.loading && page.fromState) return HubLine(stringResource(R.string.settings_hub_loading))
    return when (page) {
        SettingsPage.Models -> modelsLine(state)
        SettingsPage.Agent -> HubLine(stringResource(if (state.customInstructions.isBlank()) R.string.settings_hub_agent_summary else R.string.settings_hub_agent_custom))
        SettingsPage.Permissions -> HubLine(permissionsSummary(state.tools, state.reviewerMode))
        SettingsPage.Voice -> HubLine(stringResource(R.string.settings_hub_voice_summary))
        SettingsPage.Battery -> HubLine(stringResource(R.string.settings_hub_battery_summary))
        SettingsPage.Phone -> HubLine(stringResource(R.string.settings_hub_phone_summary))
        SettingsPage.Integrations -> integrationsLine(state)
        SettingsPage.Ssh -> HubLine(sshSummary(state))
        SettingsPage.Logins -> HubLine(stringResource(R.string.settings_hub_logins_summary))
        SettingsPage.Appearance -> HubLine(appearanceSummary(theme))
        SettingsPage.Backup -> HubLine(stringResource(R.string.settings_hub_backup_summary))
        else -> HubLine(stringResource(R.string.settings_hub_about_summary))
    }
}

private val SettingsPage.fromState: Boolean
    get() = this in setOf(SettingsPage.Models, SettingsPage.Agent, SettingsPage.Permissions, SettingsPage.Integrations, SettingsPage.Ssh)

/** "3 providers"; first, when there is one, what a provider waits for: a draft's review, a sign-in, a key. */
@Composable
internal fun modelsLine(state: SettingsUiState): HubLine {
    val drafts = state.providerDrafts
    val problem = state.providers.firstNotNullOfOrNull { providerProblem(it) }
    return when {
        drafts.size == 1 -> HubLine(stringResource(R.string.settings_hub_models_draft_named, drafts[0].draft.name), Tone.Caution)
        drafts.isNotEmpty() -> HubLine(pluralStringResource(R.plurals.settings_hub_models_drafts, drafts.size, drafts.size), Tone.Caution)
        problem != null -> HubLine(problem, Tone.Caution)
        state.providers.isEmpty() -> HubLine(stringResource(R.string.settings_hub_models_none))
        else -> HubLine(pluralStringResource(R.plurals.settings_hub_models_providers, state.providers.size, state.providers.size))
    }
}

/** What [row] waits for before it can answer: "Google Gemini has no key", "ChatGPT is signed out"; null when it can. */
@Composable
internal fun providerProblem(row: ProviderRow): String? {
    val provider = row.config
    val text = when {
        provider.addressUnconfirmed -> R.string.settings_hub_models_check_address
        !provider.needsCredential || row.hasKey -> return null
        provider.signsIn -> R.string.settings_hub_models_signed_out
        else -> R.string.settings_hub_models_no_key
    }
    return stringResource(text, providerName(provider.name))
}

/** "Asks before risky steps", unless the user let tools that ask by default run without asking: then how many. */
@Composable
internal fun permissionsSummary(tools: List<ToolRow>, mode: ReviewerMode): String {
    val loosened = tools.count { it.defaultPolicy == ToolPolicy.ASK && it.policy == ToolPolicy.ALLOW }
    val base = if (loosened == 0) stringResource(R.string.settings_hub_permissions_asks) else pluralStringResource(R.plurals.settings_hub_permissions_loosened, loosened, loosened)
    return if (mode == ReviewerMode.OFF) base else summaryJoin(base, stringResource(R.string.settings_hub_permissions_reviewer_on))
}

/** What is connected. Telegram's remote mode keeps a connection open (battery), so it's said until it times out. */
@Composable
private fun integrationsLine(state: SettingsUiState): HubLine {
    val remoteOn by rememberBefore(state.telegramRemote.switchesOffAt)
    return if (remoteOn) HubLine(stringResource(R.string.settings_hub_remote_on_description), Tone.Live) else HubLine(integrationsSummary(state))
}

@Composable
internal fun integrationsSummary(state: SettingsUiState): String {
    val connected = state.integrations.filter { it.second }.map { it.first.name }
    return when {
        connected.isEmpty() -> stringResource(R.string.settings_hub_integrations_none)
        connected.size <= 2 -> stringResource(R.string.settings_hub_integrations_names, connected.joinToString(", "))
        else -> pluralStringResource(R.plurals.settings_hub_integrations_count, connected.size, connected.size)
    }
}

/** The machines by name, or how many when there are more than two. */
@Composable
internal fun sshSummary(state: SettingsUiState): String = when (val n = state.sshHosts.size) {
    0 -> stringResource(R.string.settings_hub_ssh_none)
    1, 2 -> state.sshHosts.joinToString(", ") { it.alias }
    else -> pluralStringResource(R.plurals.settings_hub_ssh_machines, n, n)
}

/** "System theme · English": the language where Android lets an app have its own (13 and later). */
@Composable
private fun appearanceSummary(theme: ThemeMode?): String {
    val context = LocalContext.current
    // Changing it recreates the screen, which reads it again here.
    val language = remember(context) { if (AppLocale.supported) AppLocale.get(context) else null }
    val themeText = when (theme) {
        ThemeMode.LIGHT -> stringResource(R.string.settings_hub_theme_light)
        ThemeMode.DARK -> stringResource(R.string.settings_hub_theme_dark)
        else -> stringResource(R.string.settings_hub_theme_system)
    }
    return if (language == null) themeText else summaryJoin(themeText, languageSummaryText(language))
}

/** Locus's version name, for About. */
@Composable
internal fun appVersion(): String? {
    val context = LocalContext.current
    return remember(context) { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() }
}
