package dev.locus.core.ui

import dev.locus.core.agent.mcp.SignInPage
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.mcp.SignInConsent
import dev.locus.core.designsystem.ConfirmSheet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import dev.locus.core.designsystem.SheetFor

/** The sign-in page a view model's MCP sign-in is waiting to open, until the user goes on or the sign-in is cancelled. */
class McpSignInConsent : SignInConsent {
    private val _page = MutableStateFlow<SignInPage?>(null)
    val page: StateFlow<SignInPage?> = _page
    private var answer = CompletableDeferred<Unit>()

    override suspend fun ask(page: SignInPage) {
        val mine = CompletableDeferred<Unit>()
        answer = mine
        _page.value = page
        try {
            mine.await()
        } finally {
            if (answer === mine) _page.value = null
        }
    }

    fun goOn() {
        answer.complete(Unit)
    }
}

/** Names the site before the browser opens it; [onCancel] stops the sign-in. Shows nothing while nothing waits. */
@Composable
fun McpSignInSheet(consent: McpSignInConsent, onCancel: () -> Unit) {
    val waiting by consent.page.collectAsState()
    SheetFor(waiting) { page ->
        ConfirmSheet(
            title = stringResource(R.string.ui_mcp_sign_in_title, page.page),
            message = stringResource(R.string.ui_mcp_sign_in_message, page.server, page.page),
            confirmLabel = stringResource(R.string.ui_mcp_sign_in_open),
            onConfirm = consent::goOn,
            onDismiss = onCancel,
        )
    }
}
