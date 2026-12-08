package dev.locus.feature.chat.agents

/** What the sign-in sheet can do; the screen wires it to [dev.locus.core.data.acp.ExternalAgents]. */
internal class SignInActions(
    /** Starts (or starts again) the agent's own sign-in, hidden in Locus's Linux. */
    val onStart: () -> Unit = {},
    val onSubmit: (String) -> Unit = {},
    val onAnswer: (Boolean) -> Unit = {},
    /** Stops the sign-in command. */
    val onCancel: () -> Unit = {},
    /** Closes the sheet once nothing runs. */
    val onDismiss: () -> Unit = {},
    /** Signed in: whatever was waiting goes on (the chat's message, a new chat). */
    val onSignedIn: () -> Unit = {},
    /** Locus's terminal with this command typed in: the way out when the sheet can't read the sign-in. */
    val onTerminal: (String) -> Unit = {},
)
