package dev.locus.feature.chat.agents

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.agent.ToolException
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.MachineFolder
import dev.locus.core.data.acp.MachineFolders
import dev.locus.core.data.ssh.SshRefusedException
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WorkingStatusLine
import dev.locus.core.model.SettingsDestination
import dev.locus.feature.chat.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** The folder browser: the folder on screen, whether another is loading, and what went wrong. */
data class FolderUi(
    val folder: MachineFolder? = null,
    val loading: Boolean = true,
    /** The connection's or the machine's own words. */
    val error: String? = null,
    /** The machine refused (its host key, the login): the fix is in its settings. */
    val refused: Boolean = false,
)

/** Browses one machine's folders, over one connection for as long as the sheet is open ([MachineFolders]). */
@HiltViewModel
class MachineFolderViewModel @Inject constructor(private val folders: MachineFolders) : ViewModel() {
    private val _state = MutableStateFlow(FolderUi())
    val state: StateFlow<FolderUi> = _state.asStateFlow()

    private var job: Job? = null
    private var asks = Channel<String?>(Channel.CONFLATED)
    private var hostId = ""

    /** The path last asked for, for Try again. */
    private var wanted: String? = null

    /** Connects to [host] and opens [path], the login's home folder without one. */
    fun start(host: String, path: String?) {
        stop()
        hostId = host
        wanted = path
        _state.value = FolderUi()
        val mine = Channel<String?>(Channel.CONFLATED).also { asks = it }
        mine.trySend(path)
        job = viewModelScope.launch {
            try {
                folders.browse(host) { list -> for (ask in mine) show(ask, list) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SshRefusedException) {
                failed(e.message, refused = true)
            } catch (e: ToolException) {
                failed(e.message)
            } catch (e: java.io.IOException) {
                failed(e.message)
            }
        }
    }

    private suspend fun show(path: String?, list: suspend (String?) -> MachineFolder) {
        try {
            val found = list(path)
            _state.value = FolderUi(found, loading = false)
        } catch (e: ToolException) {
            // A folder that can't be read (no permission, gone): the one before stays, to go elsewhere from.
            failed(e.message)
        }
    }

    private fun failed(message: String?, refused: Boolean = false) = _state.update { it.copy(loading = false, error = message.orEmpty(), refused = refused) }

    fun open(path: String) {
        wanted = path
        _state.update { it.copy(loading = true, error = null) }
        // The connection ended meanwhile: a new one.
        if (job?.isActive == true) asks.trySend(path) else start(hostId, path)
    }

    fun retry() = start(hostId, wanted)

    fun stop() {
        job?.cancel()
        job = null
    }
}

/** Picks a folder on [machine] for an agent to work in, starting at [start] or the home folder; [onUse] gets its path. */
@Composable
internal fun MachineFolderSheet(machine: AgentMachine, start: String?, onDismiss: () -> Unit, viewModel: MachineFolderViewModel = hiltViewModel(), onUse: (String) -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(machine.hostId) { viewModel.start(machine.hostId, start) }
    val close = { viewModel.stop(); onDismiss() }
    MachineFolderSheet(machine, state, onDismiss = close, onOpen = viewModel::open, onRetry = viewModel::retry) { path ->
        viewModel.stop()
        onUse(path)
    }
}

@Composable
internal fun MachineFolderSheet(machine: AgentMachine, state: FolderUi, onDismiss: () -> Unit, onOpen: (String) -> Unit, onRetry: () -> Unit, onUse: (String) -> Unit) {
    val folder = state.folder
    // The whole disk isn't a folder to work in ([AgentPlace.cleanFolder]).
    val usable = folder?.path?.let(AgentPlace::cleanFolder)
    LocusSheet(
        title = stringResource(R.string.agents_folder_title),
        subtitle = stringResource(R.string.agents_where_on_machine, machine.alias),
        onDismiss = onDismiss,
        action = stringResource(R.string.agents_folder_use),
        actionEnabled = usable != null && !state.loading,
        onAction = { usable?.let(onUse) },
    ) {
        if (folder != null) CommandBlock(folder.path, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (state.error != null) FolderError(state, onRetry)
        if (state.loading) {
            WorkingStatusLine(if (folder == null) stringResource(R.string.agents_folder_connecting, machine.alias) else stringResource(R.string.agents_folder_opening), maxLines = 2)
        }
        if (folder != null) FolderList(folder, enabled = !state.loading, onOpen)
    }
}

@Composable
private fun FolderList(folder: MachineFolder, enabled: Boolean, onOpen: (String) -> Unit) {
    val parent = folder.parent
    if (parent != null || folder.folders.isNotEmpty()) {
        CardGroup {
            if (parent != null) {
                ListRow(
                    title = stringResource(R.string.agents_folder_up), subtitle = parent, onClick = { onOpen(parent) }, enabled = enabled,
                    leading = { IconTile(LocusIcons.Back) },
                )
            }
            folder.folders.forEachIndexed { i, name ->
                if (i > 0 || parent != null) GroupDivider(inset = Insets.iconRow)
                ListRow(title = name, onClick = { onOpen(folder.child(name)) }, enabled = enabled, leading = { IconTile(LocusIcons.Folder) }, trailing = { RowChevron() })
            }
        }
    }
    if (folder.folders.isEmpty()) SupportingText(stringResource(R.string.agents_folder_empty), style = LocusType.rowSupporting)
    if (folder.more) SupportingText(stringResource(R.string.agents_folder_more, folder.folders.size), style = LocusType.rowSupporting)
}

@Composable
private fun FolderError(state: FolderUi, onRetry: () -> Unit) {
    val settings = Locus.settings
    Banner(state.error.orEmpty(), Tone.Critical, title = stringResource(R.string.agents_folder_failed), actionsBelow = true) {
        if (state.refused) TextButton(onClick = { settings?.open(SettingsDestination.Ssh) }) { Text(stringResource(R.string.agents_machine_open_ssh)) }
        TextButton(onClick = onRetry) { Text(stringResource(R.string.agents_try_again)) }
    }
}
