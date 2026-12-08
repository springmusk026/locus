package dev.locus.feature.chat.agents

import dev.locus.feature.chat.ChangeActions

/** What the chat can do; the route wires it to [ExternalChatViewModel]. */
internal class ExternalChatActions(
    val onBack: () -> Unit = {},
    val onSend: (String) -> Unit = {},
    val onStop: () -> Unit = {},
    val onAnswer: (Long, String?) -> Unit = { _, _ -> },
    val onMode: (String) -> Unit = {},
    val onAuthenticate: (String) -> Unit = {},
    val onReconnect: () -> Unit = {},
    /** Sends the message the agent answered with an error again; closes that error. */
    val onRetry: () -> Unit = {},
    val onDismissFailure: () -> Unit = {},
    /** Starts without Locus's sign-in check (it found no sign-in file, the user knows better). */
    val onTryAnyway: () -> Unit = {},
    /** The sign-in sheet's actions (docs/design/external-agents.md, "Signing in"). */
    val signIn: SignInActions = SignInActions(),
    val onInstall: () -> Unit = {},
    val onDismissInstall: () -> Unit = {},
    /** Opens Locus's terminal with this command typed in (a sign-in). */
    val onOpenTerminal: (String) -> Unit = {},
    val onOpenLinux: () -> Unit = {},
    val onDelete: () -> Unit = {},
    val changes: ChangeActions = ChangeActions(),
)

/** The chat's own sheets the dock's banners open: the sign-in sheet again, and the agent's output. */
internal class DockSheets(val onSignIn: () -> Unit = {}, val onOutput: () -> Unit = {})
