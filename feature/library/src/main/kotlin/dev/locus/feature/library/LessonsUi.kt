package dev.locus.feature.library

import dev.locus.core.ui.NoteText
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.repository.LessonEntry
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone

/** Lessons a task that read outside content wanted to keep, first on the page until each is kept or dismissed. */
@Composable
internal fun lessonsWaiting(lessons: List<LessonEntry>, onOpen: (String) -> Unit): List<Waiting> = lessons.map { entry ->
    val p = entry.proposal
    Waiting(
        key = p.id,
        title = p.topic.replace('-', ' '),
        label = stringResource(R.string.library_lessons_label),
        body = p.summary.ifBlank { stringResource(R.string.library_memory_no_summary) },
        icon = LibraryKind.MEMORY.icon,
        action = stringResource(R.string.library_action_review),
        onOpen = { onOpen(p.id) },
    )
}

/** One lesson as it would be saved, and what it was learned from: Keep (saved, marked) or Dismiss. */
@Composable
internal fun LessonSheet(entry: LessonEntry, actions: AboutYouActions, onDismiss: () -> Unit) {
    val p = entry.proposal
    LocusSheet(p.topic.replace('-', ' '), onDismiss, subtitle = p.summary.ifBlank { stringResource(R.string.library_memory_no_summary) }) {
        Notice(stringResource(R.string.library_memory_tainted, taintSources(LocalResources.current, p.taintedBy)), Tone.Caution, title = stringResource(R.string.library_lessons_label))
        CodeSurface(Modifier.fillMaxWidth()) { NoteText(p.content, Modifier.padding(Spacing.md)) }
        entry.projectName?.let { SupportingText(stringResource(R.string.library_lessons_project, it)) }
        if (p.replaces) SupportingText(stringResource(R.string.library_lessons_replaces))
        entry.chat?.let { ChatLink(it, actions.openChat) }
        SupportingText(stringResource(R.string.library_lessons_intro))
        ReviewButtons(
            onReject = { actions.dismissLesson(p.id); onDismiss() }, onApprove = { actions.keepLesson(p.id); onDismiss() },
            reject = stringResource(R.string.library_lessons_dismiss), approve = stringResource(R.string.library_lessons_keep),
        )
    }
}
