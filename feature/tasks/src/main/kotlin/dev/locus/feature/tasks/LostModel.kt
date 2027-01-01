package dev.locus.feature.tasks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.tasks.modelGone
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.ModelNames
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.SettingsDestination

/**
 * The model a task's last run asked for and the provider no longer has (docs/design/model-retirements.md, "A task whose model is
 * gone"). A task stores no model, so what its next run asks for is read from the settings: [projectName]'s, or [providerName]'s
 * default. [changed]: that is another model by now, so a new run can work.
 */
data class LostModel(val providerName: String, val projectName: String?, val changed: Boolean) {
    companion object {
        /** Null when [task]'s last run didn't fail for that. [now] is the model its next run uses; its failure names the one it asked for. */
        internal fun of(task: ScheduledTask, now: TaskModel?): LostModel? {
            if (now == null || !task.modelGone) return null
            val said = task.lastSummary.orEmpty()
            val same = listOf(now.model, ModelNames.display(now.model)).any { it.isNotBlank() && said.contains(it, ignoreCase = true) }
            return LostModel(now.provider.name, now.project?.name, changed = !same)
        }
    }
}

/** Whether this task can't run until the user picks another model. */
internal val TaskItem.needsModel: Boolean get() = lostModel?.changed == false

/** A task whose model is gone, on amber: what the provider said, whose model it is, and the button that changes it. */
@Composable
internal fun ModelGoneTask(row: TaskRowState, index: Int, count: Int, modifier: Modifier = Modifier) {
    val lost = row.item.lostModel ?: return
    val replacement = row.item.retirement?.takeIf { it.canSwitch }
    TaskSurface(
        row, Tone.Caution, stringResource(R.string.tasks_model_gone), LocusIcons.Alert.takeIf { index == 0 }, index, count, TaskSays.LAST_RUN, modifier = modifier,
        offered = setOf(TaskButton.OPEN_RUN, TaskButton.MODEL),
        about = {
            failureReason(row.task)?.let { Reason(it, whole = row.open) }
            val resources = LocalResources.current
            val whose = replacement?.status?.retirement?.replacement?.let { inheritedText(resources, replacement, lost.providerName, ModelNames.display(it)) }
                ?: whereToChangeText(resources, lost.projectName, lost.providerName)
            SupportingText(whose, Modifier.padding(top = Spacing.xs), style = LocusType.rowSupporting)
        },
    ) { ModelButtons(row, replacement, lost, Modifier.padding(top = Spacing.lg)) }
}

/** "Open the run", and the switch: to the maker's replacement, or to the page where the default is chosen. A project's model is changed in the project. */
@Composable
private fun ModelButtons(row: TaskRowState, replacement: TaskRetirement?, lost: LostModel, modifier: Modifier = Modifier) {
    val look = row.task.lastConversationId?.let { chat -> ButtonSpec(stringResource(R.string.tasks_failed_open_run), { row.actions.onOpenChat(chat) }) }
    val settings = Locus.settings
    val change = when {
        replacement != null -> ButtonSpec(
            stringResource(dev.locus.core.designsystem.R.string.common_retirement_switch, ModelNames.display(replacement.status.retirement.replacement.orEmpty())),
            { row.list.onSwitchModel(row.task) },
        )
        lost.projectName == null -> ButtonSpec(stringResource(R.string.tasks_model_gone_choose), { settings?.open(SettingsDestination.Models) })
        else -> null
    }
    when {
        look != null && change != null -> JoinedButtons(quiet = look, main = change, modifier)
        else -> (change ?: look)?.let { MainButton(it.label, it.onClick, modifier.fillMaxWidth()) }
    }
}
