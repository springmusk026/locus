package dev.locus.feature.chat.agents

import androidx.compose.runtime.Composable
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.ExternalAgentSpec

/** The sign-in sheet from the Agents list; [start] starts the chat on the phone once signed in. */
@Composable
internal fun AgentSignInSheet(spec: ExternalAgentSpec, start: PlaceChoice?, signIn: AgentSignIn?, actions: AgentsActions, close: () -> Unit) {
    val base = actions.signIn(spec.id)
    SignInSheet(
        spec,
        signIn,
        SignInActions(
            onStart = base.onStart,
            onSubmit = base.onSubmit,
            onAnswer = base.onAnswer,
            onCancel = base.onCancel,
            onDismiss = { base.onDismiss(); close() },
            onSignedIn = {
                base.onDismiss()
                close()
                start?.let { actions.onStart(spec.id, it) }
            },
            onTerminal = { command -> close(); base.onTerminal(command) },
        ),
    )
}
