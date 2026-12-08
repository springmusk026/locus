package dev.locus.feature.chat.agents

/** What the Agents screen can do; the route wires it to [AgentsViewModel]. */
internal class AgentsActions(
    val onBack: () -> Unit = {},
    val onInstall: (String) -> Unit = {},
    val onCancelInstall: () -> Unit = {},
    val onDismissInstall: () -> Unit = {},
    /** Opens Locus's terminal with this command typed in (a sign-in, the way out of the sign-in sheet). */
    val onSignIn: (String) -> Unit = {},
    /** Opens the sign-in sheet for this agent (after an install). */
    val onSignInAgent: (String) -> Unit = {},
    /** The sign-in sheet's own actions, for agent id. */
    val signIn: (String) -> SignInActions = { SignInActions() },
    /** Signs this agent out with its vendor's own command. */
    val onSignOut: (String) -> Unit = {},
    val onStart: (agentId: String, projectId: String?, hostId: String?) -> Unit = { _, _, _ -> },
    val onExplained: () -> Unit = {},
    val onOpenChat: (String) -> Unit = {},
    val onSaveCustom: (name: String, command: String, id: String?) -> Unit = { _, _, _ -> },
    val onRemoveCustom: (String) -> Unit = {},
    /** Files → Linux, where Linux is set up. */
    val onOpenLinux: () -> Unit = {},
    /** The agent's earlier sessions (session/list) in the screen's folder: show for agent id, more, hide, open one. */
    val onShowSessions: (String) -> Unit = {},
    val onMoreSessions: () -> Unit = {},
    val onHideSessions: () -> Unit = {},
    val onOpenSession: (dev.locus.core.data.acp.AcpSessionInfo) -> Unit = {},
    /** Reads this agent's plan quota now (its sheet's Refresh). */
    val onRefreshQuota: (String) -> Unit = {},
)
