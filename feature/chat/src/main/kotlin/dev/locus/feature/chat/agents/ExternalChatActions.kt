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
    val onInstall: () -> Unit = {},
    val onDismissInstall: () -> Unit = {},
    /** Opens Locus's terminal with this command typed in (a sign-in). */
    val onOpenTerminal: (String) -> Unit = {},
    val onOpenLinux: () -> Unit = {},
    val onDelete: () -> Unit = {},
    val changes: ChangeActions = ChangeActions(),
)
