package dev.locus.feature.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.IconShape
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WorkingStatusLine
import dev.locus.core.designsystem.relativeTime
import dev.locus.core.designsystem.shortRelativeTime

/** Projects on Home; All lists every one. */
private const val HOME_PROJECTS = 4

/**
 * Projects on Home: the ones that need the user first, then the most recently active ([homeProjects]), as joined rows. Each
 * says how many chats and when, or that a chat in it works or waits for an approval. New project ends the list; All opens
 * the whole one. With none yet, one row says what a project is (docs/design/projects.md, "On home").
 */
@Composable
internal fun HomeProjects(projects: List<HomeProject>, actions: HomeActions, modifier: Modifier = Modifier) {
    val title = stringResource(R.string.chat_home_projects)
    Column(modifier) {
        if (projects.isEmpty()) {
            SectionLabel(title, large = true)
            JoinedList {
                piece {
                    ListRow(
                        title = stringResource(R.string.chat_projects_new),
                        subtitle = stringResource(R.string.chat_home_projects_hint),
                        subtitleMaxLines = 2,
                        onClick = actions.onNewProject,
                        leading = { ShapedIcon(LocusIcons.Add) },
                    )
                }
            }
            return@Column
        }
        SectionLabel(title, action = stringResource(R.string.chat_home_all), large = true, onAction = actions.onOpenProjects)
        JoinedList {
            projects.take(HOME_PROJECTS).forEachIndexed { i, p -> piece { ProjectRow(p, i) { actions.onOpenProject(p.project.id) } } }
            piece { ListRow(stringResource(R.string.chat_projects_new), onClick = actions.onNewProject, leading = { ShapedIcon(LocusIcons.Add) }) }
        }
    }
}

/** Neighbours differ in shape, so a glance tells them apart. */
@Composable
internal fun ProjectIcon(index: Int) = ShapedIcon(LocusIcons.Folder, tone = Tone.Brand, shape = if (index % 2 == 0) IconShape.Clover else IconShape.Sunny)

@Composable
private fun ProjectRow(p: HomeProject, index: Int, onClick: () -> Unit) {
    val spoken = projectSpoken(p)
    ListRow(
        title = p.project.name,
        modifier = Modifier.semantics { contentDescription = spoken },
        onClick = onClick,
        leading = { ProjectIcon(index) },
        titleMaxLines = 2,
        strong = true,
        // Said by the row's description, all of it.
        meta = { Column(Modifier.clearAndSetSemantics {}) { ProjectState(p) } },
    )
}

/** What happens in it now, else how many chats and when it was last used. */
@Composable
private fun ProjectState(p: HomeProject) = when {
    p.approvals == 1 -> StatusLine(stringResource(R.string.chat_home_project_needs_approval), Tone.Caution)
    p.approvals > 1 -> StatusLine(pluralStringResource(R.plurals.chat_home_project_n_need_approval, p.approvals, p.approvals), Tone.Caution)
    p.running == 1 -> WorkingStatusLine(stringResource(R.string.chat_home_working_status))
    p.running > 1 -> WorkingStatusLine(pluralStringResource(R.plurals.chat_home_project_n_working, p.running, p.running))
    p.chats == 0 -> SupportingText(stringResource(R.string.chat_home_project_no_chats))
    else -> SupportingText("${pluralStringResource(R.plurals.chat_home_chats, p.chats, p.chats)} · ${shortRelativeTime(p.lastActive)}", maxLines = 1)
}

/** All of a project's row as TalkBack reads it. */
@Composable
private fun projectSpoken(p: HomeProject): String = listOfNotNull(
    stringResource(R.string.chat_home_project_spoken, p.project.name),
    if (p.chats == 0) stringResource(R.string.chat_home_project_no_chats) else pluralStringResource(R.plurals.chat_home_chats, p.chats, p.chats),
    if (p.chats > 0) stringResource(R.string.chat_home_project_last_active, relativeTime(p.lastActive)) else null,
    when {
        p.approvals > 0 -> pluralStringResource(R.plurals.chat_home_project_spoken_approvals, p.approvals, p.approvals)
        p.running > 0 -> pluralStringResource(R.plurals.chat_home_project_spoken_working, p.running, p.running)
        else -> null
    },
).joinToString(", ")
