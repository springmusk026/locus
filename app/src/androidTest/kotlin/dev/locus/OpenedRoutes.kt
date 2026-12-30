package dev.locus

import android.content.res.Resources
import androidx.navigation3.runtime.NavKey
import dev.locus.core.designsystem.pathRes
import dev.locus.core.model.SettingsDestination
import dev.locus.core.designsystem.R as DesignR
import dev.locus.feature.activity.R as ActivityR
import dev.locus.feature.analytics.R as AnalyticsR
import dev.locus.feature.browser.R as BrowserR
import dev.locus.feature.chat.R as ChatR
import dev.locus.feature.library.R as LibraryR
import dev.locus.feature.onboarding.R as OnboardingR
import dev.locus.feature.settings.R as SettingsR
import dev.locus.feature.tasks.R as TasksR
import dev.locus.feature.workspace.R as WorkspaceR

/** A screen ScreensOpenTest opens: its [route], and the [title] that shows it's the one on screen. */
internal class OpenedRoute(val route: NavKey, val title: (Resources) -> String) {
    constructor(route: NavKey, titleRes: Int) : this(route, { it.getString(titleRes) })
}

/** What the routes about one thing are opened on: a chat, a coding agent's chat and a project, each with its title. */
internal class OpenedData(val chat: String, val agentChat: String, val project: String) {
    companion object {
        const val CHAT = "Lisbon in May"
        const val AGENT_CHAT = "Fix the login test"
        const val PROJECT = "Garden plans"
    }
}

/**
 * Every route in Routes.kt, with what it needs to open. A new route goes here: until it does,
 * RoutesListedTest (JVM, on every pull request) and ScreensOpenTest fail. RoutesListedTest reads this
 * file, so routes are named in it only where they're opened.
 */
internal fun openedRoutes(data: OpenedData): List<OpenedRoute> = listOf(
    OpenedRoute(ConversationsRoute, ChatR.string.chat_brand),
    OpenedRoute(ChatRoute(data.chat)) { OpenedData.CHAT },
    OpenedRoute(ExternalChatRoute(data.agentChat)) { OpenedData.AGENT_CHAT },
    OpenedRoute(AgentsRoute(), ChatR.string.agents_title),
    OpenedRoute(ProjectsRoute, ChatR.string.chat_projects_title),
    OpenedRoute(ProjectRoute(data.project)) { OpenedData.PROJECT },
    OpenedRoute(ProjectEditRoute(), ChatR.string.chat_projecteditor_new),
    OpenedRoute(ProjectEditRoute(data.project), ChatR.string.chat_projecteditor_edit),
    OpenedRoute(ProjectRulesRoute(data.project), ChatR.string.chat_rules_title),
    OpenedRoute(SettingsRoute(), DesignR.string.designsystem_settings),
    OpenedRoute(OnDeviceModelsRoute, SettingsR.string.settings_ondevice_library_title),
    OpenedRoute(OnDeviceSearchRoute("qwen"), SettingsR.string.settings_ondevice_search_title),
    OpenedRoute(OnDeviceModelRoute("catalog:qwen3.5-2b")) { "Qwen3.5 2B" },
    OpenedRoute(WorkspaceRoute(), WorkspaceR.string.workspace_files_title),
    OpenedRoute(TerminalRoute, WorkspaceR.string.workspace_terminal_title),
    OpenedRoute(TerminalCommandRoute("uname -a"), WorkspaceR.string.workspace_terminal_title),
    OpenedRoute(LinuxRoute, WorkspaceR.string.workspace_linux_title),
    OpenedRoute(LinuxHealthRoute, WorkspaceR.string.workspace_health_title),
    OpenedRoute(LinuxPackagesRoute, WorkspaceR.string.workspace_packages_title),
    OpenedRoute(ActivityRoute(), ActivityR.string.activity_screen_title),
    OpenedRoute(ActivityRoute(failed = true, lastWeek = true), ActivityR.string.activity_screen_title),
    OpenedRoute(ActivityRoute(data.chat)) { OpenedData.CHAT },
    OpenedRoute(BrowserRoute(), BrowserR.string.browser_screen_title),
    OpenedRoute(BrowserRoute(standalone = true), BrowserR.string.browser_screen_title_standalone),
    OpenedRoute(LibraryRoute(tab = 0), LibraryR.string.library_title),
    OpenedRoute(LibraryRoute(tab = 1), LibraryR.string.library_title),
    OpenedRoute(LibraryRoute(tab = 2), LibraryR.string.library_title),
    OpenedRoute(TasksRoute, TasksR.string.tasks_list_title),
    OpenedRoute(AnalyticsRoute, AnalyticsR.string.analytics_screen_title),
    OpenedRoute(UsageLimitsRoute(), AnalyticsR.string.limits_title),
    OpenedRoute(OnboardingRoute, OnboardingR.string.onboarding_step_intro),
    OpenedRoute(PersonaRoute, OnboardingR.string.onboarding_identity_route_title),
)

/** Every page inside Settings, from the enum itself, opened as a "Settings → …" link opens it: a new one is in the test at once. */
internal fun openedSettingsPages(): List<OpenedRoute> =
    SettingsDestination.entries.map { page -> OpenedRoute(AppNavigation.settingsLink(page), page.pathRes().last()) }
