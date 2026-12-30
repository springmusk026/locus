package dev.locus.feature.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.DestinationLink
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.IntegrationIcon
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.destinationPath
import dev.locus.core.ui.displayName

/** Settings → About & privacy → Where your data goes (docs/design/privacy-map.md). */
@Composable
internal fun PrivacyRoute(onBack: () -> Unit, navigation: PrivacyNavigation, viewModel: PrivacyViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // Each time the page is shown: a connector added in Library or a channel set up meanwhile is in the map.
    LaunchedEffect(viewModel) { viewModel.refresh() }
    PrivacySettings(state.map, onBack, navigation)
}

@Composable
internal fun PrivacySettings(map: PrivacyMap?, onBack: () -> Unit, navigation: PrivacyNavigation = PrivacyNavigation()) {
    SettingsPageScaffold(stringResource(R.string.settings_privacy_title), onBack) {
        if (map == null) {
            item(key = "loading") { LoadingState(Modifier.fillParentMaxHeight(LOADING_HEIGHT)) }
            return@SettingsPageScaffold
        }
        item { SectionNote(stringResource(R.string.settings_privacy_intro), NotePadding) }
        modelsSection(map, navigation)
        webSection(map, navigation)
        servicesSection(map, navigation)
        channelsSection(map, navigation)
        machinesSection(map, navigation)
        agentsSection(map, navigation)
        locusSection(map, navigation)
        item {
            DestinationLink(
                destinationPath(stringResource(R.string.settings_about_activity_name)),
                onNavigate = navigation.activity,
                modifier = NotePadding,
                hint = stringResource(R.string.settings_about_activity_hint),
            )
        }
    }
}

private fun LazyListScope.modelsSection(map: PrivacyMap, nav: PrivacyNavigation) {
    item { SectionLabel(stringResource(R.string.settings_privacy_models_section), large = true) }
    item { SectionNote(stringResource(R.string.settings_privacy_models_note)) }
    item {
        JoinedList {
            if (map.providers.isEmpty()) {
                piece {
                    PrivacyRow(stringResource(R.string.settings_privacy_models_none_title), stringResource(R.string.settings_privacy_models_none_body), LocusIcons.Key) {
                        nav.page(SettingsPage.Models)
                    }
                }
            }
            map.providers.forEach { p ->
                piece { ProviderDestinationRow(p) { nav.page(SettingsPage.Models) } }
            }
        }
    }
    // With no model, helpers and the reviewer have nowhere to send anything: only the catalogue can show.
    if (map.providers.isNotEmpty() || map.catalog) item { HelpersCard(map, nav) }
    // What the agent reads on the phone (calendar, email, pages) goes to the chat's model provider as context.
    item {
        JoinedList(Modifier.padding(top = Spacing.md)) {
            piece {
                PrivacyRow(stringResource(R.string.settings_privacy_phone_data_title), stringResource(R.string.settings_privacy_phone_data_body), LocusIcons.Calendar) {
                    nav.page(SettingsPage.Phone)
                }
            }
        }
    }
    item { SectionNote(stringResource(R.string.settings_privacy_models_sent), NotePadding) }
}

private fun LazyListScope.webSection(map: PrivacyMap, nav: PrivacyNavigation) {
    item { SectionLabel(stringResource(R.string.settings_privacy_web_section), large = true) }
    item {
        JoinedList {
            piece {
                val search = map.search
                val res = LocalResources.current
                ListRow(
                    title = stringResource(R.string.settings_privacy_search_title),
                    subtitle = if (search != null) {
                        stringResource(R.string.settings_privacy_search_on, search.displayName(res), search.host.orEmpty())
                    } else {
                        stringResource(R.string.settings_privacy_search_off)
                    },
                    titleMaxLines = 2,
                    subtitleMaxLines = Int.MAX_VALUE,
                    onClick = { nav.page(SettingsPage.Integrations) },
                    leading = { if (search != null) IntegrationIcon(search.id) else IconTile(LocusIcons.Search) },
                    trailing = { RowChevron() },
                )
            }
            if (map.pageReader) {
                piece {
                    PrivacyRow(
                        stringResource(R.string.settings_privacy_reader_title),
                        stringResource(R.string.settings_privacy_reader_body, Integrations.firecrawl.host.orEmpty()),
                        leading = { IntegrationIcon(Integrations.firecrawl.id) },
                    ) { nav.page(SettingsPage.Integrations) }
                }
            }
            piece {
                PrivacyRow(stringResource(R.string.settings_privacy_sites_title), stringResource(R.string.settings_privacy_sites_body), LocusIcons.Globe) {
                    nav.page(SettingsPage.Permissions)
                }
            }
            piece {
                PrivacyRow(stringResource(R.string.settings_privacy_facts_title), stringResource(R.string.settings_privacy_facts_body), LocusIcons.Sunrise) {
                    nav.page(SettingsPage.Permissions)
                }
            }
        }
    }
}

private fun LazyListScope.servicesSection(map: PrivacyMap, nav: PrivacyNavigation) {
    item { SectionLabel(stringResource(R.string.settings_privacy_services_section), large = true) }
    item { SectionNote(stringResource(R.string.settings_privacy_services_note)) }
    item {
        JoinedList {
            if (map.services.isEmpty()) {
                piece {
                    PrivacyRow(stringResource(R.string.settings_privacy_services_none_title), stringResource(R.string.settings_privacy_services_none_body), LocusIcons.Plug) {
                        nav.page(SettingsPage.Integrations)
                    }
                }
            }
            map.services.forEach { s ->
                piece {
                    val res = LocalResources.current
                    when (s.kind) {
                        ServiceDestination.Kind.Integration -> PrivacyRow(
                            Integrations.all.firstOrNull { it.id == s.id }?.displayName(res) ?: s.name,
                            s.host.orEmpty(),
                            leading = { IntegrationIcon(s.id) },
                        ) { nav.page(SettingsPage.Integrations) }
                        ServiceDestination.Kind.Connector -> PrivacyRow(
                            s.name,
                            s.host ?: stringResource(R.string.settings_privacy_services_no_address),
                            LocusIcons.Plug,
                            onClick = nav.connectors,
                        )
                        ServiceDestination.Kind.LocalConnector -> PrivacyRow(
                            s.name,
                            stringResource(R.string.settings_privacy_services_local),
                            LocusIcons.Terminal,
                            onClick = nav.connectors,
                        )
                    }
                }
            }
        }
    }
}

private fun LazyListScope.channelsSection(map: PrivacyMap, nav: PrivacyNavigation) {
    item { SectionLabel(stringResource(R.string.settings_privacy_channels_section), large = true) }
    item {
        JoinedList {
            if (map.channels.isEmpty()) {
                piece {
                    PrivacyRow(stringResource(R.string.settings_privacy_channels_none_title), stringResource(R.string.settings_privacy_channels_none_body), LocusIcons.Mail) {
                        nav.page(SettingsPage.Integrations)
                    }
                }
            }
            map.channels.forEach { c ->
                piece {
                    val res = LocalResources.current
                    PrivacyRow(
                        c.integration.displayName(res),
                        summaryJoin(c.host ?: stringResource(R.string.settings_privacy_channels_secret_address), channelWhat(c)),
                        leading = { IntegrationIcon(c.integration.id) },
                    ) { nav.page(SettingsPage.Integrations) }
                }
            }
        }
    }
}

private fun LazyListScope.machinesSection(map: PrivacyMap, nav: PrivacyNavigation) {
    item { SectionLabel(stringResource(R.string.settings_privacy_machines_section), large = true) }
    item { SectionNote(stringResource(R.string.settings_privacy_machines_note)) }
    item {
        JoinedList {
            if (map.machines.isEmpty()) {
                piece {
                    PrivacyRow(stringResource(R.string.settings_privacy_machines_none_title), stringResource(R.string.settings_privacy_machines_none_body), LocusIcons.Server) {
                        nav.page(SettingsPage.Ssh)
                    }
                }
            }
            map.machines.forEach { h ->
                piece { PrivacyRow(h.alias, if (h.port == SSH_PORT) h.host else "${h.host}:${h.port}", LocusIcons.Server) { nav.page(SettingsPage.Ssh) } }
            }
        }
    }
}

private fun LazyListScope.agentsSection(map: PrivacyMap, nav: PrivacyNavigation) {
    item { SectionLabel(stringResource(R.string.settings_privacy_agents_section), large = true) }
    item {
        JoinedList {
            piece {
                val body = stringResource(R.string.settings_privacy_agents_body)
                PrivacyRow(
                    stringResource(R.string.settings_privacy_agents_title),
                    if (map.customAgents.isEmpty()) body else summaryJoin(body, stringResource(R.string.settings_privacy_agents_custom, map.customAgents.joinToString(", "))),
                    LocusIcons.Code,
                    onClick = nav.agents,
                )
            }
            piece {
                PrivacyRow(stringResource(R.string.settings_privacy_voice_title), stringResource(R.string.settings_privacy_voice_body), LocusIcons.Mic) {
                    nav.page(SettingsPage.Voice)
                }
            }
            // Lock Locus is there: with it on, a lock screen shows none of a notification.
            piece {
                PrivacyRow(stringResource(R.string.settings_privacy_notices_title), stringResource(R.string.settings_privacy_notices_body), LocusIcons.Chats) {
                    nav.page(SettingsPage.About)
                }
            }
            map.voice?.let { p ->
                piece {
                    PrivacyRow(stringResource(R.string.settings_privacy_own_voice_title), stringResource(R.string.settings_privacy_own_voice_body, p.name, providerHost(p).orEmpty()), LocusIcons.Speaker) {
                        nav.page(SettingsPage.Voice)
                    }
                }
            }
        }
    }
}

private fun LazyListScope.locusSection(map: PrivacyMap, nav: PrivacyNavigation) {
    item { SectionLabel(stringResource(R.string.settings_privacy_locus_section), large = true) }
    item {
        JoinedList {
            map.updates?.let { updates ->
                piece { PrivacyRow(stringResource(R.string.settings_about_privacy_updates_title), updatesText(updates), LocusIcons.Clock) { nav.page(SettingsPage.About) } }
            }
            // Report a reply (docs/design/report-reply.md): only what the user previews and sends, to this host.
            map.reports?.let { host ->
                piece { PrivacyRow(stringResource(R.string.settings_privacy_reports_title), stringResource(R.string.settings_privacy_reports_body, host), LocusIcons.Alert) { nav.activity() } }
            }
            piece {
                PrivacyRow(stringResource(R.string.settings_privacy_telemetry_title), stringResource(R.string.settings_privacy_telemetry_body), LocusIcons.Activity) {
                    nav.page(SettingsPage.Diagnostics)
                }
            }
            piece { PrivacyRow(stringResource(R.string.settings_privacy_downloads_title), stringResource(R.string.settings_privacy_downloads_body), LocusIcons.Import) }
        }
    }
    item { SectionLabel(stringResource(R.string.settings_privacy_stays_section), large = true) }
    item {
        JoinedList {
            piece { PrivacyRow(stringResource(R.string.settings_about_privacy_files_title), stringResource(R.string.settings_about_privacy_files_body), LocusIcons.Folder) }
            piece { PrivacyRow(stringResource(R.string.settings_about_privacy_keys_title), stringResource(R.string.settings_about_privacy_keys_body), LocusIcons.Key) }
            piece {
                PrivacyRow(stringResource(R.string.settings_privacy_backup_title), stringResource(R.string.settings_privacy_backup_body), LocusIcons.Restore) {
                    nav.page(SettingsPage.Backup)
                }
            }
        }
    }
}

private const val SSH_PORT = 22
private const val LOADING_HEIGHT = 0.6f
