package dev.locus.feature.chat.agents

/** What the Agents screen can do; the route wires it to [AgentsViewModel]. */
internal class AgentsActions(
    val onBack: () -> Unit = {},
    val onInstall: (String) -> Unit = {},
    val onCancelInstall: () -> Unit = {},
    val onDismissInstall: () -> Unit = {},
    /** Opens Locus's terminal with this command typed in (a sign-in). */
    val onSignIn: (String) -> Unit = {},
    val onStart: (agentId: String, projectId: String?, hostId: String?) -> Unit = { _, _, _ -> },
    val onExplained: () -> Unit = {},
    val onOpenChat: (String) -> Unit = {},
    val onSaveCustom: (name: String, command: String, id: String?) -> Unit = { _, _, _ -> },
    val onRemoveCustom: (String) -> Unit = {},
    /** Files → Linux, where Linux is set up. */
    val onOpenLinux: () -> Unit = {},
)
