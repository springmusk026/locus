package dev.locus.feature.library

import dev.locus.core.data.mcp.McpServerSkill
import dev.locus.core.data.mcp.McpSkillFile
import dev.locus.core.data.mcp.McpSkillFileDiffers
import dev.locus.core.data.mcp.McpSkillList
import dev.locus.core.data.mcp.McpSkills
import dev.locus.core.designsystem.UiText
import dev.locus.core.model.runCatchingCancellable
import dev.locus.core.ui.userText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The file of a server's skill at [path] being fetched, or why that failed ([error]). */
internal data class FetchedFile(val path: String, val error: UiText? = null)

/** The skills part of a connector's page (docs/design/mcp-connectors.md, "Skills from servers"), for [LibraryViewModel]. */
internal class ServerSkillsModel(private val skills: McpSkills, private val scope: CoroutineScope, private val act: (suspend () -> Unit) -> Unit) {
    /** By connector id. */
    val lists: StateFlow<Map<String, McpSkillList>> get() = skills.lists

    private val _file = MutableStateFlow<SkillFileView?>(null)

    /** The file the user is reading. */
    val file: StateFlow<SkillFileView?> = _file

    private val _fetching = MutableStateFlow<FetchedFile?>(null)

    /** The file they asked for, until it is here. */
    val fetching: StateFlow<FetchedFile?> = _fetching

    private var fetch: Job? = null

    private val refreshing = mutableMapOf<String, Job>()

    /** Lists [id]'s skills again, in place of a listing still going on. */
    fun refresh(id: String) {
        refreshing[id]?.cancel()
        refreshing[id] = scope.launch { skills.refresh(id) }
    }

    /** Lists [id]'s skills now, and again each time its settings change under the page: another key, a new sign-in. */
    suspend fun keepFresh(id: String) {
        refresh(id)
        // Both drop what was known ([McpSkills.forget]); what is there now is being listed already.
        lists.map { id in it }.distinctUntilChanged().dropWhile { !it }.filter { !it }.collect { refresh(id) }
    }

    /** Approves [skill] as it was shown. */
    fun approve(id: String, skill: McpServerSkill) = act { skills.approve(id, skill) }

    fun withdraw(id: String, uri: String) = act { skills.withdraw(id, uri) }

    /** Fetches [file] of [skill] for the user to read, in place of one still on its way. */
    fun open(id: String, skill: McpServerSkill, file: McpSkillFile) {
        fetch?.cancel()
        _fetching.value = FetchedFile(file.path)
        fetch = scope.launch {
            runCatchingCancellable { skills.read(id, file) }
                .onSuccess { bytes ->
                    // Up to 16 MB, so not on the main thread.
                    val text = withContext(Dispatchers.Default) { LibraryViewModel.textOf(bytes) }
                    _fetching.value = null
                    _file.value = SkillFileView(skill.label, file.path, bytes.size, text)
                }
                .onFailure { e ->
                    val differs = UiText.Res(R.string.library_serverskills_file_differs)
                    _fetching.value = FetchedFile(file.path, if (e is McpSkillFileDiffers) differs else e.userText(differs))
                }
        }
    }

    fun closeFile() { _file.value = null }

    /** The skill's page was closed: a file still on its way isn't wanted any more. */
    fun stopReading() {
        fetch?.cancel()
        _fetching.value = null
    }
}
