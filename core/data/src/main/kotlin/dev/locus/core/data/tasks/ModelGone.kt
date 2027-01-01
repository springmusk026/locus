package dev.locus.core.data.tasks

import dev.locus.core.llm.ConnectionErrors
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.TaskRunOutcome

/*
 * A scheduled task whose model is gone (#668, docs/design/model-retirements.md, "A task whose model is gone"): every run fails
 * the same way until the user picks another model, so Needs you asks for that once instead of reporting each failure.
 */

/** Whether a run that ended as [outcome] with [summary] failed because the provider no longer has its model. */
internal fun modelGone(outcome: TaskRunOutcome?, summary: String?): Boolean =
    outcome == TaskRunOutcome.FAILED && summary != null && ConnectionErrors.saysModelGone(summary)

/** Whether this task's last run failed because the provider no longer has its model. */
val ScheduledTask.modelGone: Boolean get() = modelGone(lastOutcome, lastSummary)
