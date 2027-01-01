package dev.locus.core.data.backup

import dev.locus.core.model.AppSettings
import dev.locus.core.model.PolicySeal
import dev.locus.core.model.ProxyMode
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.ToolPolicy

/** The kinds of thing that let Locus do more without asking than it does out of the box, in the order the preview lists them. */
enum class PermissionKind {
    /** Tools set to Allow. */
    TOOLS,

    /** "Allow for this chat" and "Always allow" answers, by site, folder, recipient or command. */
    APPROVALS,

    /** Projects with tools the user made looser than in the rest of Locus. */
    PROJECTS,

    /** The safety reviewer, which answers for the user. */
    REVIEWER,

    /** Auto, which works in every chat without asking. */
    AUTO,

    /** Scheduled and event tasks that are on. */
    TASKS,

    /** Project rules that run a command. */
    RULES,

    /** Projects whose commands run on an SSH machine. */
    REMOTES,

    /** Coding agents the user added by hand: each is a command Locus runs. */
    AGENTS,

    /** Connectors that run a command on this phone. */
    LOCAL_CONNECTORS,

    /** Projects whose instructions go to a coding agent. */
    AGENT_INSTRUCTIONS,

    /** Connector tools the user has approved. */
    CONNECTOR_TOOLS,

    /** Connectors' skills the user has approved. */
    CONNECTOR_SKILLS,

    /** Connected folders the agent may change, or that project chats see. */
    FOLDERS,

    /** The proxy every provider's requests go through. */
    PROXY,

    /** Providers whose requests go through a proxy of their own. */
    PROVIDER_PROXIES,

    /** Certificates that every provider's connection trusts. */
    CERTIFICATES,

    /** Providers that trust certificates of their own choice. */
    PROVIDER_CERTIFICATES,

    /** Other apps may start tasks. */
    AUTOMATION,

    /** The Telegram chat may approve calls or start tasks. */
    TELEGRAM,
}

/**
 * What a backup would allow without asking (docs/design/backup.md, "Permissions in a backup"): how many of each kind,
 * for the restore preview. [unknown]: part of it is something this version doesn't know or couldn't read; that part is
 * never restored. [settingsUnreadable]: none of its settings could be read, so none are restored.
 */
data class BackupPermissions(
    val items: Map<PermissionKind, Int> = emptyMap(),
    val unknown: Boolean = false,
    val settingsUnreadable: Boolean = false,
) {
    /** Nothing to say or to ask. */
    val isEmpty: Boolean get() = items.isEmpty() && !unknown && !settingsUnreadable

    companion object {
        fun of(s: AppSettings, tasks: Int = 0, localConnectors: Int = 0): Map<PermissionKind, Int> = mapOf(
            PermissionKind.TOOLS to s.toolPolicies.count { it.value == ToolPolicy.ALLOW },
            PermissionKind.APPROVALS to s.rememberedApprovals.size,
            PermissionKind.PROJECTS to s.projectPolicies.values.count { p -> p.widened.any { it in p.toolPolicies } },
            PermissionKind.REVIEWER to one(s.reviewerMode !in setOf(ReviewerMode.OFF, ReviewerMode.AUTO) || s.reviewerApprovesOutward),
            PermissionKind.AUTO to one(s.reviewerMode == ReviewerMode.AUTO),
            PermissionKind.TASKS to tasks,
            PermissionKind.RULES to s.projectRules.values.sumOf { list -> list.count { it.active && it.trigger.runsCommand } },
            PermissionKind.REMOTES to s.projectRemotes.size,
            PermissionKind.AGENTS to s.customAgents.size,
            PermissionKind.LOCAL_CONNECTORS to localConnectors,
            PermissionKind.AGENT_INSTRUCTIONS to s.agentInstructions.values.count { it.isNotEmpty() },
            PermissionKind.CONNECTOR_TOOLS to s.mcpToolPins.servers.values.sumOf { tools -> tools.values.count { it.hash.isNotEmpty() } },
            PermissionKind.CONNECTOR_SKILLS to s.mcpToolPins.skills.values.sumOf { skills -> skills.values.count { it.hash.isNotEmpty() } },
            PermissionKind.FOLDERS to s.connectedFolders.count { !it.readOnly || it.hiddenWritable || it.projectIds.isNotEmpty() },
            PermissionKind.PROXY to one(s.network.proxy != null),
            PermissionKind.PROVIDER_PROXIES to s.providers.count { it.network.proxyMode == ProxyMode.CUSTOM && it.network.proxy != null },
            PermissionKind.CERTIFICATES to s.network.certificates.count { it.allProviders },
            PermissionKind.PROVIDER_CERTIFICATES to s.providers.count { it.network.certificateIds.isNotEmpty() },
            PermissionKind.AUTOMATION to one(s.automationEnabled || s.automationCallers.containsValue(true)),
            PermissionKind.TELEGRAM to one(s.telegramRemote.run { approvals || inbound || widened }),
        ).filterValues { it > 0 }

        private fun one(on: Boolean) = if (on) 1 else 0

        /**
         * [s] with Locus's defaults for everything [of] counts, and every restriction kept: Ask and Deny, "never" for an
         * app, a project's connector list, rules that block a command. The seal's own idea of "only what restricts"
         * ([PolicySeal.restricted]), except that a rule that blocks goes on blocking and a connector added later is
         * trusted on its first connect as always. Requests go the way they go on this phone now ([current], [HeldNetwork]),
         * and the questions Locus asks once are asked on this phone too.
         */
        fun held(s: AppSettings, current: AppSettings = AppSettings()): AppSettings = PolicySeal.restricted(s).copy(
            projectRules = s.projectRules.mapValues { (_, list) -> list.map { if (it.trigger.runsCommand) it.copy(suspended = true, restored = it.restored || !it.suspended) else it } },
            mcpToolPins = s.mcpToolPins.heldByRestore(),
            network = HeldNetwork(s.network, current).defaults(),
            providers = s.providers.map { it.copy(network = HeldNetwork(s.network, current).of(it)) },
            planRunConfirmed = false,
            compareConfirmed = false,
            linuxConsentVersion = 0,
            externalAgentsExplained = false,
        )
    }
}
