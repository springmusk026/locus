package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.acp.AcpModes
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.designsystem.BottomDock
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.ErrorState
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.R

/** A chat with an external agent (docs/design/external-agents.md, "The chat"). */
@Composable
fun ExternalChatRoute(
    chatId: String,
    onBack: () -> Unit,
    onOpenTerminal: (String) -> Unit,
    onOpenLinux: () -> Unit,
    viewModel: ExternalChatViewModel = hiltViewModel<ExternalChatViewModel, ExternalChatViewModel.Factory>(key = chatId) { it.create(chatId) },
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val header by viewModel.header.collectAsStateWithLifecycle()
    val changed by viewModel.changed.collectAsStateWithLifecycle()
    val install by viewModel.install.collectAsStateWithLifecycle()
    val found by viewModel.found.collectAsStateWithLifecycle()
    val signIn by viewModel.signIn.collectAsStateWithLifecycle()
    ExternalChatScreen(
        header = header,
        found = found,
        state = state,
        changed = changed,
        install = install?.takeIf { it.agentId == header?.spec?.id },
        signIn = signIn,
        actions = remember(viewModel) {
            ExternalChatActions(
                onBack = onBack,
                onSend = viewModel::send,
                onStop = { viewModel.stop() },
                onAnswer = { id, option -> viewModel.answer(id, option) },
                onMode = { viewModel.setMode(it) },
                onAuthenticate = { viewModel.authenticate(it) },
                onReconnect = { viewModel.reconnect() },
                onRetry = { viewModel.retry() },
                onDismissFailure = { viewModel.dismissFailure() },
                onTryAnyway = { viewModel.tryAnyway() },
                signIn = SignInActions(
                    onStart = viewModel::startSignIn,
                    onSubmit = viewModel::submitSignIn,
                    onAnswer = viewModel::answerSignIn,
                    onCancel = viewModel::cancelSignIn,
                    onDismiss = viewModel::dismissSignIn,
                    onSignedIn = viewModel::signedIn,
                    onTerminal = onOpenTerminal,
                ),
                onInstall = viewModel::install,
                onDismissInstall = { viewModel.dismissInstall() },
                onOpenTerminal = onOpenTerminal,
                onOpenLinux = onOpenLinux,
                onDelete = { viewModel.delete(onBack) },
                changes = viewModel.changeActions,
            )
        },
    )
}

@Composable
internal fun ExternalChatScreen(
    header: ExternalChatHeader?,
    found: Boolean?,
    state: ExternalChatState,
    changed: Map<String, List<TrackedChange>>,
    install: AgentInstall?,
    actions: ExternalChatActions,
    signIn: AgentSignIn? = null,
    /** The composer's text to start with (screenshots). */
    initialText: String = "",
    /** Opens on the agent's output sheet (screenshots). */
    initialOutput: Boolean = false,
    /** False: a chat that needs a sign-in opens with its sheet closed, to show the banner (screenshots). */
    signInSheet: Boolean = true,
) {
    var text by rememberSaveable { mutableStateOf(initialText) }
    // The sign-in sheet opens by itself when the agent comes to need one; closed, the banner's Sign in opens it again.
    val needsSignIn = state.phase is ExternalPhase.SignIn
    var signInOpen by rememberSaveable { mutableStateOf(needsSignIn && signInSheet) }
    var neededBefore by rememberSaveable { mutableStateOf(needsSignIn) }
    if (needsSignIn != neededBefore) {
        neededBefore = needsSignIn
        signInOpen = needsSignIn
    }
    var outputOpen by rememberSaveable { mutableStateOf(initialOutput) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var modeSheet by rememberSaveable { mutableStateOf(false) }
    LocusScreen(
        title = header?.title ?: header?.spec?.name.orEmpty(),
        onBack = actions.onBack,
        status = header?.let { h -> { HeaderLine(h) } },
        actions = { if (header != null) ChatMenu(state.connecting, actions.onReconnect) { confirmDelete = true } },
        bottomBar = {
            if (header != null) {
                val sheets = DockSheets(onSignIn = { signInOpen = true }, onOutput = { outputOpen = true })
                ChatDock(header, state, actions, sheets, text, onTextChange = { text = it }, onModes = { modeSheet = true }) {
                    actions.onSend(text)
                    text = ""
                }
            }
        },
    ) { padding -> ChatBody(header, found, state, changed, actions, padding) }
    if (confirmDelete) {
        ConfirmSheet(
            title = stringResource(R.string.external_delete_title),
            message = stringResource(R.string.external_delete_body, header?.spec?.name.orEmpty()),
            confirmLabel = stringResource(R.string.external_delete),
            onConfirm = { confirmDelete = false; actions.onDelete() },
            onDismiss = { confirmDelete = false },
            tone = Tone.Critical,
        )
    }
    val modes = state.modes
    if (modeSheet && modes != null) ModeSheet(modes, onPick = { modeSheet = false; actions.onMode(it) }, onDismiss = { modeSheet = false })
    if (header != null) {
        ChatSheets(
            header, state, install, signIn, actions,
            signInOpen = signInOpen && needsSignIn,
            outputOpen = outputOpen,
            onCloseSignIn = { signInOpen = false },
            onCloseOutput = { outputOpen = false },
        )
    }
}

@Composable
private fun ChatBody(
    header: ExternalChatHeader?,
    found: Boolean?,
    state: ExternalChatState,
    changed: Map<String, List<TrackedChange>>,
    actions: ExternalChatActions,
    padding: PaddingValues,
) {
    when {
        found == false -> ErrorState(
            stringResource(R.string.external_gone_title),
            stringResource(R.string.external_gone_body),
            onRetry = null,
            modifier = Modifier.padding(padding),
            action = { OutlinedButton(onClick = actions.onBack) { Text(stringResource(R.string.external_back)) } },
        )
        header == null -> LoadingState(Modifier.padding(padding))
        state.transcript.items.isEmpty() -> EmptyChat(header, Modifier.padding(padding))
        else -> Transcript(state, changed, actions.changes, header.spec.name, padding)
    }
}

/** The top bar's menu: Reconnect and Delete. */
@Composable
private fun ChatMenu(connecting: Boolean, onReconnect: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menu = true }) { Icon(LocusIcons.More, contentDescription = stringResource(R.string.external_more)) }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.external_reconnect)) },
                enabled = !connecting,
                onClick = { menu = false; onReconnect() },
            )
            DropdownMenuItem(text = { Text(stringResource(R.string.external_delete)) }, onClick = { menu = false; onDelete() })
        }
    }
}

/** The bottom: what stands in the way (starting, signing in, a problem), the agent's questions, then the composer. */
@Composable
private fun ChatDock(
    header: ExternalChatHeader,
    state: ExternalChatState,
    actions: ExternalChatActions,
    sheets: DockSheets,
    text: String,
    onTextChange: (String) -> Unit,
    onModes: () -> Unit,
    onSend: () -> Unit,
) {
    BottomDock {
        // At a large font a long problem or question scrolls in place, so the composer stays on screen.
        Column(Modifier.heightIn(max = Sizes.inlineScroll * 2).verticalScroll(rememberScrollState())) {
            PhaseBanner(header, state, actions, sheets)
            state.permissions.forEach { p -> PermissionCard(p, header.spec.name, actions.onAnswer) }
        }
        ExternalComposer(
            text = text,
            onTextChange = onTextChange,
            state = state,
            agentName = header.spec.name,
            onSend = onSend,
            onStop = actions.onStop,
            onModes = onModes,
        )
    }
}

/** Under the title: the agent's logo and name, and where it runs. */
@Composable
private fun HeaderLine(header: ExternalChatHeader) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        AgentLogo(header.spec, size = IconSize.medium)
        SupportingText(stringResource(R.string.external_header, header.spec.name, whereLabel(header.where)), maxLines = 1)
    }
}

/** A new chat: who it's with, where, and the one thing to know about its tools. */
@Composable
private fun EmptyChat(header: ExternalChatHeader, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Spacing.xxl),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AgentLogo(header.spec, size = IconSize.hero)
        Text(
            stringResource(R.string.external_empty_title, header.spec.name),
            Modifier.padding(top = Spacing.lg),
            style = LocusType.stateTitle,
            textAlign = TextAlign.Center,
        )
        SupportingText(
            stringResource(R.string.external_empty_where, whereLabel(header.where), header.where.cwd),
            Modifier.padding(top = Spacing.sm).widthIn(max = Sizes.readable),
            style = LocusType.rowSupporting,
            textAlign = TextAlign.Center,
        )
        SupportingText(
            stringResource(R.string.external_empty_tools, header.spec.name),
            Modifier.padding(top = Spacing.md).widthIn(max = Sizes.readable),
            textAlign = TextAlign.Center,
        )
    }
}

/** The agent's modes (Ask, Code, Architect…): the one picked applies from the next message. */
@Composable
private fun ModeSheet(modes: AcpModes, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    LocusSheet(title = stringResource(R.string.external_mode_title), onDismiss = onDismiss) {
        CardGroup {
            modes.available.forEachIndexed { i, m ->
                if (i > 0) GroupDivider()
                ListRow(
                    title = m.name,
                    subtitle = m.description,
                    subtitleMaxLines = 3,
                    onClick = { onPick(m.id) },
                    trailing = {
                        if (m.id == modes.current) Icon(LocusIcons.Check, contentDescription = stringResource(R.string.agents_selected), tint = MaterialTheme.colorScheme.primary)
                    },
                )
            }
        }
    }
}
