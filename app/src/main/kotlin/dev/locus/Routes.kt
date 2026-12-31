package dev.locus

import androidx.navigation3.runtime.NavKey
import dev.locus.core.model.SettingsDestination
import dev.locus.core.ui.UsageTarget
import kotlinx.serialization.Serializable

@Serializable data object ConversationsRoute : NavKey

/** [draft] prefills the composer, e.g. with something shared from another app. */
/** [focusMessageId]: open the chat at this message (a search result) instead of at the end. */
/** [focusAsk]: how often this open chat was asked to jump to a message, so the same search result jumps again. */
/** [voice]: open voice mode over the chat (the Voice launcher shortcut). */
@Serializable data class ChatRoute(
    val conversationId: String,
    val draft: String? = null,
    val focusMessageId: String? = null,
    val voice: Boolean = false,
    val focusAsk: Int = 0,
) : NavKey

/**
 * Settings, on [page] when a link names one ("Settings → Models"); null opens the hub. Back from a
 * page opened this way returns to the screen the link was on.
 */
@Serializable data class SettingsRoute(val page: SettingsDestination? = null) : NavKey

/** Settings → Models → On-device models: installed models, downloads and recommendations. */
@Serializable data object OnDeviceModelsRoute : NavKey

/** Search Hugging Face for GGUF models; [query] searches at once (a gated model's "Search for …"). */
@Serializable data class OnDeviceSearchRoute(val query: String? = null) : NavKey

/** One on-device model; [key] is a `ModelKey` encoded ("catalog:qwen3.5-2b", "repo:owner/name"). */
@Serializable data class OnDeviceModelRoute(val key: String) : NavKey

/** The Workspace; with [openPath] (relative to the workspace) it opens on that file, and back from it leaves; with [openTrash], on its trash. */
@Serializable data class WorkspaceRoute(val openPath: String? = null, val openLine: Int? = null, val openTrash: Boolean = false) : NavKey

/** Interactive terminals in the Linux workspace (docs/design/terminal.md). */
@Serializable data object TerminalRoute : NavKey

/** The terminal with [command] typed into a new tab (an external agent's sign-in, docs/design/external-agents.md). */
@Serializable data class TerminalCommandRoute(val command: String) : NavKey

/** Coding agents (docs/design/external-agents.md); [projectId] starts chats in that project. */
@Serializable data class AgentsRoute(val projectId: String? = null) : NavKey

/**
 * A chat with an external agent: an alias of [ChatRoute], kept so saved back stacks still restore. It renders the
 * same gate (docs/design/unified-agent-chats.md); new links use [ChatRoute].
 */
@Serializable data class ExternalChatRoute(val chatId: String) : NavKey

/** Workspace → Linux: its state, installing it and looking after it (docs/design/linux-setup.md). Every link to install Linux opens it. */
@Serializable data object LinuxRoute : NavKey

/** Linux health and inventory, from the Linux page (docs/design/linux-health.md). */
@Serializable data object LinuxHealthRoute : NavKey

/** Installed Linux packages, from the health screen (docs/design/linux-health.md#packages). */
@Serializable data object LinuxPackagesRoute : NavKey

/**
 * Everything, or one chat's activity when [conversationId] is set. With [taskSince] set, one task's
 * entries from a task receipt: its chat and helpers between [taskSince] and [taskUntil], with
 * [taskDecisions] (ApprovalDecision names), shown as [taskLabel]. [failed]: only what failed, of the last 7 days with
 * [lastWeek] (Insights' "See what failed").
 */
@Serializable data class ActivityRoute(
    val conversationId: String? = null,
    val taskSince: Long? = null,
    val taskUntil: Long? = null,
    val taskDecisions: List<String> = emptyList(),
    val taskLabel: String? = null,
    val failed: Boolean = false,
    val lastWeek: Boolean = false,
) : NavKey

/**
 * [standalone]: the user's own browsing, opened from the Workspace, rather than the chat on screen's browser.
 * [url]: a page to open there on arrival, such as a reply's source (docs/design/web-sources.md).
 */
@Serializable data class BrowserRoute(val standalone: Boolean = false, val url: String? = null) : NavKey

/** [tab]: 0 memory, 1 skills, 2 connectors. [template]: an MCP template id to open on Connectors. */
@Serializable data class LibraryRoute(val tab: Int = 0, val template: String? = null, val suggestMemories: Boolean = false, val memory: String? = null) : NavKey

@Serializable data object TasksRoute : NavKey

/** First-run setup; also where Settings sends people to run it again. */
@Serializable data object OnboardingRoute : NavKey

/** Edit the agent's name, personality, user profile and house rules (persona files). */
@Serializable data object PersonaRoute : NavKey

/** Insights: tokens, reply times, tool outcomes and scheduled runs, counted from local data. */
@Serializable data object AnalyticsRoute : NavKey

/**
 * Usage & limits: spend, provider balances and rate limits, plan limits (docs/design/usage-limits.md). [providerId] or
 * [agentId]: whose card comes first, where a chat opened it; [host]: the computer that agent's chat runs on, null on this phone.
 */
@Serializable data class UsageLimitsRoute(val providerId: String? = null, val agentId: String? = null, val host: String? = null) : NavKey

/** Where a link to Usage & limits goes: the page, with this target's card first. */
internal fun UsageTarget.route(): NavKey = UsageLimitsRoute(providerId, agentId, host)

/** Every project (docs/design/projects.md). */
@Serializable data object ProjectsRoute : NavKey

/** One project: its setup and chats. */
@Serializable data class ProjectRoute(val projectId: String) : NavKey

/** Create a project ([projectId] null) or edit one. */
@Serializable data class ProjectEditRoute(val projectId: String? = null) : NavKey

/** A project's rules (docs/design/rules.md). */
@Serializable data class ProjectRulesRoute(val projectId: String) : NavKey
