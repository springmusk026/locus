package dev.locus.feature.tasks

import android.content.res.Resources
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.joinSentences
import dev.locus.core.model.ModelNames
import dev.locus.core.designsystem.RetirementLabel
import dev.locus.core.designsystem.retirementLabelText
import dev.locus.core.designsystem.retirementNoticeText

/*
 * A scheduled task whose runs inherit a retiring model (docs/design/model-retirements.md): a short label on its row,
 * and the full warning with "Switch to" when the row is opened and in its editor. The task stores no model, so the
 * warning says whose model a switch changes: the project's, or the provider's default for new chats too.
 */

/** "GPT-4o: Retiring 14 Jan 2027" under a task's name. */
@Composable
internal fun TaskRetirementLabel(retirement: TaskRetirement, modifier: Modifier = Modifier) {
    val label = RetirementLabel.of(retirement.status) ?: return
    LocusChip(
        stringResource(R.string.tasks_row_retirement, ModelNames.display(retirement.model), retirementLabelText(label)),
        modifier,
        tone = Tone.Caution,
    )
}

/** The full warning for [retirement], with "Switch to" calling [onSwitch] unless the provider can't be switched from here. */
@Composable
internal fun TaskRetirementWarning(retirement: TaskRetirement, onSwitch: () -> Unit, modifier: Modifier = Modifier) {
    val resources = LocalResources.current
    val replacement = retirement.status.retirement.replacement?.let(ModelNames::display)
    val notice = retirementNoticeText(resources, retirement.status, ModelNames.display(retirement.model), replacement)
    // Only the makers' own providers have retirements, so the name is the one the user saved (no preset's to translate).
    val text = when {
        replacement == null -> joinSentences(listOf(notice, whereToChangeText(resources, retirement, retirement.providerName)))
        retirement.canSwitch -> joinSentences(listOf(notice, inheritedText(resources, retirement, retirement.providerName, replacement)))
        else -> notice
    }
    if (retirement.canSwitch && replacement != null) {
        val switchLabel = stringResource(dev.locus.core.designsystem.R.string.common_retirement_switch, replacement)
        Banner(text, Tone.Caution, modifier.fillMaxWidth(), actionsBelow = true) { TextButton(onClick = onSwitch) { Text(switchLabel) } }
    } else {
        Banner(text, Tone.Caution, modifier.fillMaxWidth())
    }
}

/** Whose model the task uses, and that switching changes it for new chats too. */
internal fun inheritedText(resources: Resources, retirement: TaskRetirement, provider: String, replacement: String): String =
    retirement.projectName?.let { resources.getString(R.string.tasks_retirement_project, it, replacement) }
        ?: resources.getString(R.string.tasks_retirement_default, provider, replacement)

/** Whose model the task uses and where to change it, when there is no replacement to switch to from here. */
internal fun whereToChangeText(resources: Resources, retirement: TaskRetirement, provider: String): String =
    retirement.projectName?.let { resources.getString(R.string.tasks_retirement_choose_project, it) }
        ?: resources.getString(R.string.tasks_retirement_choose_default, provider)
