package dev.locus.feature.workspace

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.device.LinuxHeatAdvice
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.R as DesignR
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.ErrorState
import dev.locus.core.designsystem.FileTypeIcon
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusFeedbackHost
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.PredictivePages
import dev.locus.core.designsystem.ProvideLocusFeedback
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.rememberLocusFeedbackState
import dev.locus.core.designsystem.rememberPredictivePages
import dev.locus.core.designsystem.screenContentPadding
import dev.locus.core.model.ConnectedFolder
import dev.locus.feature.workspace.linux.LinuxOutcome
import dev.locus.feature.workspace.linux.asString
import dev.locus.feature.workspace.preview.FilePreview
import dev.locus.feature.workspace.preview.copyText
import dev.locus.feature.workspace.preview.defaultShowsSource
import dev.locus.feature.workspace.preview.hasSourceToggle
import dev.locus.feature.workspace.preview.openWith
import dev.locus.feature.workspace.preview.share
import dev.locus.feature.workspace.preview.textDetail

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceRoute(
    onBack: () -> Unit,
    /** Opens the interactive terminal (docs/design/terminal.md). */
    onOpenTerminal: () -> Unit = {},
    /**
     * Opens Locus's browser for the user's own browsing, beside the terminal: sites signed in to there
     * stay signed in for every chat's browser (docs/design/browser.md, "Take over and hand back").
     */
    onOpenBrowser: () -> Unit = {},
    /** Opens Linux's own page ([dev.locus.feature.workspace.linux.LinuxRoute]), from its row over the files. */
    onOpenLinux: () -> Unit = {},
    /** A file to open at once (Home's Recent files); back from it leaves the screen. Null opens the list. */
    openPath: String? = null,
    /** With [openPath]: the line to show and mark in the code viewer (a file an external agent's tool call is about). */
    openLine: Int? = null,
    /** Open on the trash, where Restore is (a chat's sync conflict banner). */
    openTrash: Boolean = false,
    viewModel: WorkspaceViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(openPath) { openPath?.let(viewModel::openFromOutside) }
    LaunchedEffect(openTrash) { if (openTrash) viewModel.showTrash(true) }
    // Workspace hosts its own messages (over the app root's), so they sit above its bottom bar.
    val feedback = rememberLocusFeedbackState()
    val context = LocalContext.current
    val noFolderPickerMessage = stringResource(R.string.workspace_files_no_folder_picker)
    val undoLabel = stringResource(R.string.workspace_files_undo)

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) viewModel.import(uris)
    }
    // The file being exported, kept while the system's picker is open: Android may end Locus meanwhile.
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val path = exporting
        exporting = null
        if (uri != null && path != null) viewModel.export(path, uri)
    }
    val export = { file: dev.locus.feature.workspace.preview.OpenFile ->
        exporting = file.path
        exportLauncher.launch(file.name)
    }
    // Connect a folder (docs/design/connected-folders.md): the system folder picker, for a new folder or to reconnect one.
    var reconnecting by rememberSaveable { mutableStateOf<String?>(null) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) viewModel.picked(uri.toString(), reconnecting)
        reconnecting = null
    }
    val pickFolder = { reconnectId: String? ->
        reconnecting = reconnectId
        try {
            folderPicker.launch(null)
        } catch (_: android.content.ActivityNotFoundException) {
            reconnecting = null
            feedback.show(noFolderPickerMessage, Tone.Caution)
        }
    }
    val names = state.connected.map { it.folder.name }
    SheetFor(state.pendingConnect?.let { it to names }) { (pending, taken) ->
        ConnectFolderSheet(pending, taken, onConnect = viewModel::connect, onDismiss = viewModel::cancelConnect)
    }
    SheetFor(state.connected.firstOrNull { it.folder.id == state.managing }) { row ->
        FolderSheet(
            row,
            state.projects,
            onSave = viewModel::saveFolder,
            onReconnect = { viewModel.manage(null); pickFolder(row.folder.id) },
            onDisconnect = { viewModel.disconnect(row.folder.id) },
            onDismiss = { viewModel.manage(null) },
        )
    }
    val inConnected = state.connectedFolder

    val resources = LocalResources.current
    LaunchedEffect(state.message, state.undoTrashId) {
        val message = state.message?.asString(resources) ?: return@LaunchedEffect
        val undo = state.undoTrashId
        // Undo runs in the host's scope, so it still restores after the message has gone.
        feedback.show(message, action = undo?.let { undoLabel }, onAction = undo?.let { id -> { viewModel.restore(id) } })
        viewModel.messageShown()
    }
    // Predictive back between the Workspace's pages (docs/design/design-system.md, "Page motion"): a file
    // peeks at its folder, the trash at its folder, a folder at its parent. Only while back stays in the
    // Workspace ([WorkspaceViewModel.canGoUp]): at the top, back is the app's, whose predictive back shows
    // the screen underneath as the finger moves.
    val page = WorkspacePage.of(state)
    val under = viewModel.upState(state)
    val previous = under?.let(WorkspacePage::of)?.takeIf { it != page }
    val pages = rememberPredictivePages(page, previous) { if (!viewModel.up()) onBack() }
    SheetFor(state.confirmingDelete) { pending -> ConfirmConnectedDelete(pending, viewModel::confirmDelete, viewModel::cancelDelete) }

    // Per-file viewer state: source/preview toggle and the top bar's fact (pages, dimensions, language).
    val openPath = state.openFile?.path
    // Opened at a line: the source, where lines are numbered, whatever the file's usual view.
    val atLine = openLine?.takeIf { openPath != null && state.openFile?.path == openPath }
    var showSource by rememberSaveable(openPath) { mutableStateOf(atLine != null || (state.openFile?.let(::defaultShowsSource) ?: false)) }
    var detail by remember(openPath) { mutableStateOf<String?>(null) }
    var menuOpen by remember(openPath) { mutableStateOf(false) }

    val folderActions = FolderListActions(
        onOpen = viewModel::open,
        onImport = { importLauncher.launch(arrayOf("*/*")) },
        onOpenTerminal = onOpenTerminal,
        onOpenBrowser = onOpenBrowser,
        onOpenTrash = { viewModel.showTrash(true) },
        onOpenLinux = onOpenLinux,
        onConnect = { pickFolder(null) },
        onOpenConnected = viewModel::openConnected,
        onManage = { viewModel.manage(it) },
    )
    val heatServices by viewModel.heatServices.collectAsStateWithLifecycle()
    val pdfPassword by viewModel.pdfPassword.collectAsStateWithLifecycle()
    ProvideLocusFeedback(feedback) {
    if (page == WorkspacePage(".")) LinuxOutcome()
    val file = state.openFile
    LocusScreen(
        when {
            file != null -> file.name
            state.opening != null -> state.opening.orEmpty().substringAfterLast('/')
            state.showTrash -> stringResource(R.string.workspace_files_trash_title)
            state.folder == "." -> stringResource(R.string.workspace_files_title)
            else -> state.folder.substringAfterLast('/')
        },
        onBack = { if (!viewModel.up()) onBack() },
        // Workspace and Trash are the app's own pages; a folder and a file are the user's things.
        largeTitle = page.own,
        subtitle = if (page.trash && state.trash.isNotEmpty()) stringResource(R.string.workspace_trash_note) else null,
        status = if (page.own) null else ({
            if (file == null && state.opening == null && inConnected != null) {
                ConnectedFolderStatus(state.folder)
                return@LocusScreen
            }
            val where = when {
                file != null -> file.path
                state.opening != null -> state.opening.orEmpty()
                else -> "/workspace/${state.folder}"
            }
            if (file != null) {
                val facts = listOfNotNull(Formatter.formatShortFileSize(context, file.size), detail ?: textDetail(file)).joinToString(" · ")
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    FileTypeIcon(file.path, isDirectory = false, size = IconSize.medium)
                    SupportingText(facts, style = LocusType.mono, maxLines = 1)
                }
            } else {
                SupportingText(where, style = LocusType.mono, maxLines = 1)
            }
        }),
        actions = {
            when {
                file != null -> {
                    if (hasSourceToggle(file)) {
                        TextButton(onClick = { showSource = !showSource }) { Text(stringResource(if (showSource) R.string.workspace_files_preview else R.string.workspace_files_source)) }
                    }
                    Box {
                        IconButton(onClick = { menuOpen = true }) { Icon(LocusIcons.More, contentDescription = stringResource(R.string.workspace_files_actions)) }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.workspace_files_open_with)) }, onClick = { menuOpen = false; openWith(context, file, feedback) })
                            DropdownMenuItem(text = { Text(stringResource(R.string.workspace_files_share)) }, onClick = { menuOpen = false; share(context, file, feedback) })
                            DropdownMenuItem(text = { Text(stringResource(R.string.workspace_files_export)) }, onClick = { menuOpen = false; export(file) })
                            if (file.text != null) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.workspace_files_copy_text)) }, onClick = { menuOpen = false; copyText(context, file, feedback) })
                            }
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.workspace_files_delete), color = Locus.colors.critical) },
                                leadingIcon = { Icon(LocusIcons.Trash, contentDescription = null, tint = Locus.colors.critical) },
                                onClick = { menuOpen = false; viewModel.requestDelete(file.path) },
                            )
                        }
                    }
                }
                state.showTrash -> if (state.trash.isNotEmpty()) EmptyTrashAction(viewModel::emptyTrash)
                !page.own -> FolderActions(folderActions, inConnected)
            }
        },
        snackbarHost = { LocusFeedbackHost(feedback) },
        bottomBar = {
            if (heatServices.isNotEmpty()) {
                HeatNotice(heatServices, onDismiss = viewModel::dismissHeatServices, onStop = viewModel::stopServicesForHeat)
            }
        },
    ) { padding ->
        val live = WorkspaceView(state, showSource, atLine)
        PredictivePages(
            pages, page, live, depth = { it.depth }, previous = previous, under = under?.let(::WorkspaceView), snapshots = WORKSPACE_SNAPSHOTS,
        ) { shownPage, view ->
            val shown = view?.state ?: return@PredictivePages LoadingState(Modifier.padding(padding))
            val open = shown.openFile
            val connected = shown.connectedFolder
            when {
                open != null -> androidx.compose.runtime.CompositionLocalProvider(dev.locus.feature.workspace.preview.LocalCodeLine provides view.line) {
                    FilePreview(
                        open,
                        showSource = view.showSource,
                        onExport = { export(open) },
                        // Only the file on screen sets the top bar's fact, not one animating out.
                        onDetail = { if (shownPage == page) detail = it },
                        modifier = Modifier.padding(padding),
                        // Only the file on screen has its password; a snapshot never holds it.
                        pdfPassword = if (shownPage == page) viewModel.pdfPasswordFor(open, pdfPassword) else null,
                        onPdfPassword = { viewModel.givePdfPassword(open, it) },
                    )
                }
                // Opened on a file from elsewhere: its viewer is on the way, not the folder list.
                shown.opening != null -> LoadingState(Modifier.padding(padding))
                shown.showTrash -> TrashList(shown, viewModel::restore, viewModel::purge, screenContentPadding(padding))
                shown.loading -> LoadingState(Modifier.padding(padding))
                shown.folderError != null -> dev.locus.core.designsystem.ErrorState(
                    title = stringResource(R.string.workspace_files_folder_error_title),
                    message = shown.folderError?.asString().orEmpty(),
                    // A connected folder that is gone comes back by picking it again, which is what the message says.
                    onRetry = { if (connected != null) pickFolder(connected.id) else viewModel.refresh() },
                    retryLabel = stringResource(if (connected != null) R.string.workspace_files_reconnect else DesignR.string.common_try_again),
                    modifier = Modifier.padding(padding),
                    action = if (connected != null) ({ TextButton(onClick = viewModel::refresh) { Text(stringResource(DesignR.string.common_try_again)) } }) else null,
                )
                shown.entries.isEmpty() && connected != null -> EmptyState(
                    title = stringResource(R.string.workspace_files_folder_empty_title),
                    body = stringResource(R.string.workspace_files_connected_empty_body, connected.name),
                    modifier = Modifier.padding(padding),
                    icon = LocusIcons.Folder,
                )
                shown.entries.isEmpty() && shown.folder != "." -> EmptyState(
                    title = stringResource(R.string.workspace_files_folder_empty_title),
                    body = stringResource(R.string.workspace_files_empty_body),
                    modifier = Modifier.padding(padding),
                    icon = LocusIcons.Folder,
                )
                else -> FolderList(shown, screenContentPadding(padding), folderActions)
            }
        }
    }
    } // ProvideLocusFeedback
}

/**
 * "Delete report.pdf?" for a file in a connected folder: it goes from the person's own storage (and
 * whatever syncs it), so unlike a workspace file it asks first. Locus still keeps a copy in Trash.
 */
@Composable
internal fun ConfirmConnectedDelete(pending: PendingDelete, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ConfirmSheet(
        title = stringResource(R.string.workspace_files_delete_connected_title, pending.name),
        message = stringResource(R.string.workspace_files_delete_connected_message, pending.folder),
        confirmLabel = stringResource(R.string.workspace_files_delete),
        tone = Tone.Critical,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

/** A folder's bar: Import (or a connected folder's settings), and the places Workspace's top shows as doors. */
@Composable
private fun FolderActions(actions: FolderListActions, connected: ConnectedFolder?) = Row {
    if (connected == null) {
        IconButton(onClick = actions.onImport) { Icon(LocusIcons.Import, contentDescription = stringResource(R.string.workspace_files_import)) }
    } else {
        IconButton(onClick = { actions.onManage(connected.id) }) { Icon(LocusIcons.Settings, contentDescription = stringResource(R.string.workspace_files_folder_settings, connected.name)) }
    }
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(LocusIcons.More, contentDescription = stringResource(R.string.workspace_files_more)) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            listOf(
                R.string.workspace_files_terminal to actions.onOpenTerminal,
                R.string.workspace_files_browser to actions.onOpenBrowser,
                R.string.workspace_files_trash_title to actions.onOpenTrash,
            ).forEach { (label, go) -> DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { open = false; go() }) }
        }
    }
}

/** The phone is critically hot and Linux programs run: stopping them is offered, never done unasked. */
@Composable
internal fun HeatNotice(services: List<String>, onDismiss: () -> Unit, onStop: () -> Unit) =
    StateSurface(Tone.Caution, Modifier.navigationBarsPadding().padding(horizontal = Spacing.lg, vertical = Spacing.sm)) {
        StateHeader(stringResource(R.string.workspace_heat_title), Tone.Caution, icon = LocusIcons.Alert)
        Text(LinuxHeatAdvice.messageText(services).asString(), Modifier.padding(top = Spacing.md), style = LocusType.rowSupporting)
        JoinedButtons(
            ButtonSpec(stringResource(R.string.workspace_heat_not_now), onDismiss),
            ButtonSpec(stringResource(R.string.workspace_heat_stop_services), onStop),
            Modifier.padding(top = Spacing.lg),
        )
    }
