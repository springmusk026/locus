package dev.locus.feature.chat

import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.shownChatTitle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.pressable
import dev.locus.core.designsystem.relativeTime
import dev.locus.core.model.MemoryScope
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.IconShape
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.JoinedPiece
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.joinedItems

/** Every project, newest activity first, and a way to make one (docs/design/projects.md). */
@Composable
fun ProjectsRoute(
    onBack: () -> Unit,
    onOpenProject: (String) -> Unit,
    onNewProject: () -> Unit,
    viewModel: ProjectsViewModel = hiltViewModel(),
) {
    val rows by viewModel.rows.collectAsStateWithLifecycle()
    LocusScreen(
        stringResource(R.string.chat_projects_title),
        onBack = onBack,
        // With none yet, the empty state's own New project button is the one way in.
        actions = { if (!rows.isNullOrEmpty()) IconButton(onClick = onNewProject) { Icon(LocusIcons.Add, contentDescription = stringResource(R.string.chat_projects_new)) } },
        largeTitle = true,
    ) { padding ->
        val list = rows ?: run {
            LoadingState(Modifier.padding(padding))
            return@LocusScreen
        }
        if (list.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding)) {
                EmptyState(
                    stringResource(R.string.chat_projects_empty_title),
                    stringResource(R.string.chat_projects_empty_body),
                    icon = LocusIcons.Folder,
                    action = { MainButton(stringResource(R.string.chat_projects_new), onNewProject) },
                )
            }
            return@LocusScreen
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = Spacing.lg, end = Spacing.lg, top = padding.calculateTopPadding() + Spacing.xs, bottom = padding.calculateBottomPadding() + Spacing.xxl),
        ) {
            itemsIndexed(list, key = { _, row -> row.project.id }) { i, row ->
                JoinedPiece(i, list.size) {
                    ListRow(
                        title = row.project.name,
                        subtitle = projectSummary(row),
                        onClick = { onOpenProject(row.project.id) },
                        leading = { ProjectIcon(i) },
                        trailing = { RowChevron() },
                        titleMaxLines = 2,
                        strong = true,
                    )
                }
            }
        }
    }
}

/** "3 chats · 2 days ago": the folder is on the project's own screen (it usually repeats the name). */
@Composable
private fun projectSummary(row: ProjectRow): String = listOfNotNull(
    pluralStringResource(R.plurals.chat_projects_chats, row.chats, row.chats),
    row.lastActive?.let { relativeTime(it) },
).joinToString(" · ")

/** One project: what it is set up with, its chats, and a new chat inside it. */
@Composable
fun ProjectRoute(
    projectId: String,
    onBack: () -> Unit,
    onOpenChat: (String) -> Unit,
    onEdit: () -> Unit,
    /** The Agents screen for this project: a chat with Claude, Codex or another coding agent in its folder. */
    onOpenAgents: () -> Unit = {},
    viewModel: ProjectsViewModel = hiltViewModel(),
) {
    val rows by viewModel.rows.collectAsStateWithLifecycle()
    val chatsFlow = remember(projectId) { viewModel.chats(projectId) }
    val chats by chatsFlow.collectAsStateWithLifecycle()
    val agents by viewModel.agents.collectAsStateWithLifecycle()
    val runs by viewModel.runs.collectAsStateWithLifecycle()
    // A locked chat this session hasn't unlocked is listed as "Locked chat" (docs/design/app-lock.md).
    val lock = viewModel.lock.collectAsStateWithLifecycle().value ?: dev.locus.core.model.AppLockStatus()
    val row = rows?.firstOrNull { it.project.id == projectId }
    val title = row?.project?.name ?: stringResource(R.string.chat_project_screen_title)
    LocusScreen(
        title,
        onBack = onBack,
        // Named once the projects are read.
        opensAs = if (rows == null) "" else title,
        // The folder is the first row below; nothing to edit for a project that isn't there.
        actions = { if (row != null) IconButton(onClick = onEdit) { Icon(LocusIcons.Edit, contentDescription = stringResource(R.string.chat_project_screen_edit)) } },
        largeTitle = true,
    ) { padding ->
        if (rows != null && row == null) {
            Box(Modifier.fillMaxSize().padding(padding)) {
                EmptyState(stringResource(R.string.chat_project_screen_not_found), stringResource(R.string.chat_project_screen_not_found_body), icon = LocusIcons.Folder) {
                    OutlinedButton(onClick = onBack) { Text(stringResource(R.string.chat_project_screen_back)) }
                }
            }
            return@LocusScreen
        }
        val project = row?.project ?: run {
            LoadingState(Modifier.padding(padding))
            return@LocusScreen
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = Spacing.lg, end = Spacing.lg, top = padding.calculateTopPadding() + Spacing.xs, bottom = padding.calculateBottomPadding() + Spacing.xxl),
        ) {
            item(key = "new") {
                MainButton(stringResource(R.string.chat_project_screen_new_chat), { viewModel.newChat(project.id, onOpenChat) }, Modifier.fillMaxWidth().padding(vertical = Spacing.sm), icon = LocusIcons.Add)
            }
            item(key = "agents") {
                MainButton(stringResource(R.string.chat_project_screen_agents), onOpenAgents, Modifier.fillMaxWidth(), icon = LocusIcons.Code, tonal = true)
            }
            item(key = "setup") {
                JoinedList(Modifier.padding(top = Spacing.lg)) {
                    piece { ListRow(title = stringResource(R.string.chat_project_screen_folder), subtitle = project.folder, onClick = onEdit, leading = { ShapedIcon(LocusIcons.Folder, tone = Tone.Brand, shape = IconShape.Clover) }) }
                    piece {
                        ListRow(
                            title = stringResource(R.string.chat_project_screen_memory),
                            subtitle = when (project.memoryScope) {
                                MemoryScope.PROJECT_ONLY -> stringResource(R.string.chat_project_screen_memory_only)
                                MemoryScope.PROJECT_AND_GLOBAL -> stringResource(R.string.chat_project_screen_memory_then_general)
                            },
                            subtitleMaxLines = 2,
                            onClick = onEdit,
                            leading = { ShapedIcon(LocusIcons.Library, tone = Tone.Brand, shape = IconShape.Sunny) },
                        )
                    }
                    piece { ListRow(title = stringResource(R.string.chat_project_screen_model), subtitle = row.modelLabel.asString(), onClick = onEdit, leading = { ShapedIcon(LocusIcons.Server, tone = Tone.Brand, shape = IconShape.Cookie4) }) }
                }
            }
            item(key = "note") {
                SectionNote(
                    stringResource(R.string.chat_project_screen_note),
                    Modifier.padding(top = Spacing.sm),
                )
            }
            item(key = "chats-label") { SectionLabel(stringResource(R.string.chat_project_screen_chats), large = true) }
            if (chats.isEmpty()) {
                item(key = "no-chats") { SectionNote(stringResource(R.string.chat_project_screen_no_chats)) }
            }
            joinedItems(chats, key = { it.id }) { c ->
                // An agent chat names its agent beside the time (no leading icon: Locus's chats here have none).
                val agent = agents[c.id]?.takeIf { c.external }
                ListRow(
                    title = if (lock.redactInApp(c.id)) stringResource(R.string.chat_lock_hidden_title) else shownChatTitle(c.title),
                    meta = { ChatRowState(runs[c.id]) { SupportingText(listOfNotNull(relativeTime(c.updatedAt), agent?.name).joinToString(" · "), maxLines = 1) } },
                    onClick = { onOpenChat(c.id) },
                    trailing = { RowChevron() },
                    titleMaxLines = 2,
                    strong = true,
                )
            }
        }
    }
}

/**
 * The chip under a chat's title naming its project; tap for what the project means for this chat. Its touch area
 * is 48dp tall without growing the header ([headerLineTarget]).
 */
@Composable
internal fun ProjectChip(name: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.headerLineTarget(Modifier.pressable(onClick)).padding(top = Spacing.xxs),
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(LocusIcons.Folder, contentDescription = null, modifier = Modifier.size(IconSize.small), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        SupportingText(name, style = LocusType.chip, maxLines = 1)
    }
}
