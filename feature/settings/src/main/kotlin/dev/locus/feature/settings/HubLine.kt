package dev.locus.feature.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.rememberBefore
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.ThemeMode
import dev.locus.core.model.ToolPolicy
import dev.locus.core.ui.providerName

/** A row's line: a fact ([Tone.Neutral]), something that needs the user ([Tone.Caution]) or that runs right now ([Tone.Live]). */
internal data class HubLine(val text: String, val tone: Tone = Tone.Neutral)

@Composable
internal fun hubLine(page: SettingsPage, state: SettingsUiState, theme: ThemeMode?): HubLine {
    // Until the settings are read, one word rather than a guess that then changes.
    if (state.loading && page.fromState) return HubLine(stringResource(R.string.settings_hub_loading))
    return when (page) {
        SettingsPage.Models -> modelsLine(state)
        SettingsPage.Agent -> HubLine(stringResource(if (state.customInstructions.isBlank()) R.string.settings_hub_agent_summary else R.string.settings_hub_agent_custom))
        SettingsPage.Permissions -> HubLine(permissionsSummary(state.tools, state.reviewerMode))
        SettingsPage.Integrations -> integrationsLine(state)
        SettingsPage.Ssh -> HubLine(sshSummary(state))
        SettingsPage.Appearance -> HubLine(appearanceSummary(theme))
        else -> HubLine(stringResource(PlainLines.getValue(page)))
    }
}

/** What is behind a page whose row has no state to show. */
private val PlainLines = mapOf(
    SettingsPage.Voice to R.string.settings_hub_voice_summary,
    SettingsPage.Battery to R.string.settings_hub_battery_summary,
    SettingsPage.Phone to R.string.settings_hub_phone_summary,
    SettingsPage.Logins to R.string.settings_hub_logins_summary,
    SettingsPage.Backup to R.string.settings_hub_backup_summary,
    SettingsPage.About to R.string.settings_hub_about_summary,
)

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

/** "homelab, vps-fra": how the hub's rows put things side by side, with the language's own comma. */
@Composable
private fun listJoin(vararg parts: String): String = listJoin(parts.asList())

@Composable
private fun listJoin(parts: List<String>): String = parts.reduce { all, part -> stringResource(R.string.settings_hub_list_join, all, part) }

/** "Asks before risky steps", unless the user let tools that ask by default run without asking: then how many. */
@Composable
internal fun permissionsSummary(tools: List<ToolRow>, mode: ReviewerMode): String {
    if (mode == ReviewerMode.AUTO) return stringResource(R.string.settings_hub_permissions_auto)
    val loosened = tools.count { it.defaultPolicy == ToolPolicy.ASK && it.policy == ToolPolicy.ALLOW }
    val base = if (loosened == 0) stringResource(R.string.settings_hub_permissions_asks) else pluralStringResource(R.plurals.settings_hub_permissions_loosened, loosened, loosened)
    return if (mode == ReviewerMode.OFF) base else listJoin(base, stringResource(R.string.settings_hub_permissions_reviewer_on))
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
        connected.size <= 2 -> stringResource(R.string.settings_hub_integrations_names, listJoin(connected))
        else -> pluralStringResource(R.plurals.settings_hub_integrations_count, connected.size, connected.size)
    }
}

/** The machines by name, or how many when there are more than two. */
@Composable
internal fun sshSummary(state: SettingsUiState): String = when (val n = state.sshHosts.size) {
    0 -> stringResource(R.string.settings_hub_ssh_none)
    1, 2 -> listJoin(state.sshHosts.map { it.alias })
    else -> pluralStringResource(R.plurals.settings_hub_ssh_machines, n, n)
}

/** "System theme, English": the language Locus speaks, chosen for it or the phone's. */
@Composable
private fun appearanceSummary(theme: ThemeMode?): String {
    // The app's own language where one was chosen, else the phone's; one Locus doesn't have reads "Same as phone".
    val language = appLanguageFor(LocalConfiguration.current.locales[0].toLanguageTag())?.tag.orEmpty()
    val themeText = when (theme) {
        ThemeMode.LIGHT -> stringResource(R.string.settings_hub_theme_light)
        ThemeMode.DARK -> stringResource(R.string.settings_hub_theme_dark)
        else -> stringResource(R.string.settings_hub_theme_system)
    }
    return listJoin(themeText, languageSummaryText(language))
}

/** Locus's version name, for About. */
@Composable
internal fun appVersion(): String? {
    val context = LocalContext.current
    return remember(context) { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() }
}
