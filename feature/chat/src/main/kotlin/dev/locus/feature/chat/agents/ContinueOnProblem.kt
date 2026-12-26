package dev.locus.feature.chat.agents

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.acp.MoveProblem
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.R

/** Why it didn't go on; the chat is as it was. Going on anyway is offered only where the user can judge the risk. */
@Composable
internal fun ProblemThere(review: ContinueReview, problem: MoveProblem, note: String, actions: ContinueActions) {
    val asked = review.run?.request
    val away = problem is MoveProblem.OldAway
    val files = problem is MoveProblem.Files
    Banner(
        problemText(review, problem), if (away || files) Tone.Caution else Tone.Critical, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        title = stringResource(R.string.continue_on_problem_title), actionsBelow = true,
    ) {
        if (away || files) {
            // What they said yes to before stays said.
            TextButton(onClick = { actions.onContinue(note, away || asked?.oldMayRun == true, files || asked?.filesDiffer == true) }, enabled = review.mayGo(note)) {
                Text(stringResource(R.string.continue_on_anyway))
            }
        }
    }
}

@Composable
private fun problemText(review: ContinueReview, problem: MoveProblem): String {
    val name = review.spec.name
    val from = review.from.orEmpty().ifEmpty { stringResource(R.string.continue_on_old_computer) }
    return when (problem) {
        // The agent's state says what's missing.
        MoveProblem.NotReady -> stringResource(R.string.continue_on_problem_not_ready, name)
        is MoveProblem.Target -> problem.message?.ifBlank { null } ?: stringResource(R.string.continue_on_problem_folder, review.folder)
        MoveProblem.Sending -> stringResource(R.string.continue_on_problem_sending)
        is MoveProblem.OldAway -> listOf(stringResource(R.string.continue_on_problem_away, name, from), problem.message).filter { it.isNotBlank() }.joinToString("\n")
        MoveProblem.StillThere -> stringResource(R.string.continue_on_problem_still, name, from)
        is MoveProblem.Files -> filesText(problem)
        is MoveProblem.Failed -> problem.message.ifBlank { stringResource(R.string.continue_on_failed) }
    }
}

@Composable
private fun filesText(problem: MoveProblem.Files): String = listOfNotNull(
    problem.conflicts.takeIf { it.isNotEmpty() }?.let { stringResource(if (problem.up) R.string.continue_on_problem_conflicts else R.string.continue_on_problem_conflicts_down, names(it)) },
    problem.left.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.continue_on_problem_left, names(it)) },
).joinToString("\n")

/** The first of [all] by name, and how many more. */
@Composable
internal fun names(all: List<String>): String {
    val more = all.size - NAMES
    val shown = all.take(NAMES).joinToString(", ")
    return if (more > 0) pluralStringResource(R.plurals.continue_on_and_more, more, shown, more) else shown
}

private const val NAMES = 8
