package dev.locus.feature.chat.agents

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentMoves
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SheetPages
import dev.locus.feature.chat.R

/**
 * "Continue on…" over the chat: the place, then the review, with the install and the sign-in the agent needs there.
 * Returns what opens it, for the chat's menu; null while there's nothing to go on with (no message yet, an agent Locus
 * no longer has).
 */
@Composable
internal fun rememberContinueOn(
    chatId: String,
    state: ExternalChatState,
    onOpenChat: (String) -> Unit,
    onOpenTerminal: (String) -> Unit,
    onOpenLinux: () -> Unit,
    model: ContinueModel = hiltViewModel<ContinueOnViewModel, ContinueOnViewModel.Factory>(key = "continue:$chatId") { it.create(chatId) },
): (() -> Unit)? {
    val places by model.places.collectAsStateWithLifecycle()
    val run by model.run.collectAsStateWithLifecycle()
    var picking by rememberSaveable { mutableStateOf(false) }
    var picked by rememberSaveable(stateSaver = PICK_SAVER) { mutableStateOf<PlaceChoice?>(null) }
    val now = places ?: return null
    val close = { picking = false; picked = null; model.seen() }
    // The chat's screen came back while it moves, or after it couldn't: the review again, as it was.
    LaunchedEffect(run != null) { run?.let { r -> if (picked == null) { if (r.chatId == null) picked = PlaceChoice(r.request.place.hostId, now.projectId, r.request.place.folder) else model.seen() } } }
    val open by rememberUpdatedState(onOpenChat)
    LaunchedEffect(run?.chatId) {
        run?.chatId?.takeIf { picked != null }?.let { id -> close(); open(id) }
    }
    SheetFor(now.takeIf { picking }) { now ->
        PlaceSheet(
            now.row, now.options, now.where, now.projectId, last = now.suggested, action = stringResource(R.string.continue_on_next),
            title = stringResource(R.string.continue_on_title), isCurrent = now::isCurrent,
            onDismiss = { picking = false },
            onInstall = { picking = false; picked = PlaceChoice(null, now.projectId, null); model.install(null) },
            onStart = { choice -> picking = false; picked = choice },
        )
    }
    // Moved: the review goes away as it was, before the run is cleared.
    val going = picked != null && run?.chatId == null
    SheetFor(picked) { ContinueSteps(it, now, state, model, onOpenTerminal, onOpenLinux, close, open = going) }
    return { picking = true }.takeIf { state.transcript.items.any { it is ExternalItem.User && !it.notSent } }
}

private val PICK_SAVER = androidx.compose.runtime.saveable.listSaver<PlaceChoice?, String?>(
    save = { p -> p?.let { listOf(it.hostId, it.projectId, it.folder) }.orEmpty() },
    restore = { saved -> if (saved.isEmpty()) null else PlaceChoice(saved[0], saved[1], saved[2]) },
)

/**
 * The review for [choice], or the install or sign-in it needs first; both come back to the review. No longer [open], the
 * sheet slides away with the step it last showed: the run and the sign-in it reads are cleared as it closes.
 */
@Composable
private fun ContinueSteps(
    choice: PlaceChoice,
    places: ContinuePlaces,
    state: ExternalChatState,
    model: ContinueModel,
    onOpenTerminal: (String) -> Unit,
    onOpenLinux: () -> Unit,
    close: () -> Unit,
    open: Boolean,
) {
    val spec = places.row.spec
    val host = choice.hostId
    val alias = host?.let { places.where.machine(it)?.alias.orEmpty() }
    val plan by model.plan.collectAsStateWithLifecycle()
    val run by model.run.collectAsStateWithLifecycle()
    val phoneInstall by model.phoneInstall.collectAsStateWithLifecycle()
    val machineInstall by model.machineInstall.collectAsStateWithLifecycle()
    val signIn by model.signIn.collectAsStateWithLifecycle()
    var signingIn by rememberSaveable { mutableStateOf(false) }
    var edited by rememberSaveable(choice) { mutableStateOf(run?.request?.note) }
    LaunchedEffect(choice) {
        model.plan(choice.place, fresh = true)
        if (host != null && !places.denied) model.check(host)
    }
    // The agent went on while the sheet is open: the note says what was said meanwhile, until the user edits it.
    LaunchedEffect(choice, state.transcript.items.size, state.working) { if (run?.running != true) model.plan(choice.place, fresh = false) }
    val install = installThere(spec, host, phoneInstall, machineInstall)
    val step = when {
        install != null -> ContinueStep.Install(install)
        signingIn -> ContinueStep.SignIn(signIn?.takeIf { it.agentId == spec.id && it.hostId == host })
        else -> ContinueStep.Review(
            ContinueReview(
                spec, alias, places.options.folders(host).firstOrNull { it.choice == choice }?.path ?: choice.folder.orEmpty(),
                AgentThere(places.row.status, places.where.states[MachineAgent(spec.id, host.orEmpty())], places.denied),
                from = places.current.hostId?.let { places.where.machine(it)?.alias.orEmpty() },
                working = state.working, queued = state.queue.size, plan = plan, run = run,
            ),
        )
    }
    SheetPages(step.takeIf { open }) { shown ->
        when (shown) {
            is ContinueStep.Install -> InstallThere(spec, host, alias, shown.install, model, onOpenTerminal, onOpenLinux)
            is ContinueStep.SignIn -> SignInSheet(
                spec, shown.signIn,
                model.signInActions(host, close = { signingIn = false }, onTerminal = onOpenTerminal), machine = alias,
            )
            is ContinueStep.Review -> ContinueOnSheet(
                shown.review,
                ContinueActions(
                    onContinue = { note, oldMayRun, filesDiffer -> model.start(AgentMoves.Request(choice.place, note, oldMayRun, filesDiffer)) },
                    onCancel = model::cancel,
                    onDismiss = close,
                    onReplan = { model.plan(choice.place, fresh = true) },
                    onOpenLinux = onOpenLinux,
                    there = MachineAgentActions(
                        onCheck = { host?.let(model::check) },
                        onInstall = { model.install(host) },
                        onSignIn = { signingIn = true },
                    ),
                ),
                edited, onEdit = { edited = it },
            )
        }
    }
}

/** The install of [spec]'s agent where the chat goes on, if there is one: on this phone, or on [host]. */
private fun installThere(spec: ExternalAgentSpec, host: String?, phone: AgentInstall?, machine: AgentInstall?): AgentInstall? =
    (if (host == null) phone else machine?.takeIf { it.hostId == host })?.takeIf { it.agentId == spec.id }

/** What "Continue on…" shows for a place, with all it reads: what the agent needs there first, or the review. */
private sealed interface ContinueStep {
    data class Install(val install: AgentInstall) : ContinueStep

    data class SignIn(val signIn: AgentSignIn?) : ContinueStep

    data class Review(val review: ContinueReview) : ContinueStep
}

/** The install where the chat goes on, as on the Agents screen; done, the review is back. */
@Composable
private fun InstallThere(
    spec: ExternalAgentSpec,
    host: String?,
    alias: String?,
    install: AgentInstall,
    model: ContinueModel,
    onOpenTerminal: (String) -> Unit,
    onOpenLinux: () -> Unit,
) {
    if (host != null) {
        MachineInstallSheet(
            spec, alias.orEmpty(), install, onCancel = { model.cancelInstall(host) },
            onDismiss = { model.dismissInstall(host); model.check(host) }, onRetry = { model.install(host) },
        )
    } else {
        InstallSheet(
            spec, install,
            AgentsActions(
                onInstall = { model.install(null) }, onCancelInstall = { model.cancelInstall(null) }, onDismissInstall = { model.dismissInstall(null) },
                onSignIn = onOpenTerminal, onOpenLinux = onOpenLinux,
            ),
        )
    }
}
