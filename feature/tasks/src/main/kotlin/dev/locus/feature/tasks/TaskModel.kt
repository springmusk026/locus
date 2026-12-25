package dev.locus.feature.tasks

import dev.locus.core.agent.workflow.WorkflowRender
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModelRetirements
import dev.locus.core.model.Project
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RetirementStatus
import dev.locus.core.model.ScheduledTask
import java.time.Instant

/*
 * The model a scheduled task's runs use (docs/design/model-retirements.md). A task stores none: each run opens its
 * chat on the default provider, in its workflow's project when it has one (ScheduledRun.openChat), and a project
 * that sets a provider gives the chat that provider and its model (ConversationRepository.buildPrompt). The same
 * rules here, so the row warns about the model the next run really asks for.
 */

/** The provider and model a task's run chat starts with. [project] is set when the project's model is the one used. */
internal data class TaskModel(val provider: ProviderConfig, val model: String, val project: Project? = null)

/** A retiring model a task's runs inherit, as its row and editor show it. */
data class TaskRetirement(
    val status: RetirementStatus,
    val model: String,
    val providerName: String,
    /** The project whose model changes on a switch; null when it is the provider's default model. */
    val projectName: String? = null,
    /** False without a replacement, and for a provider whose address isn't confirmed: Settings → Models confirms it, not a switch from here. */
    val canSwitch: Boolean = true,
)

/** The project [task]'s workflow runs in, if it has one. */
internal fun taskProjectId(task: ScheduledTask): String? =
    WorkflowRender.split(task.prompt).second?.let(WorkflowRender::planInNote)?.project

/**
 * What a run chat opened in [project] (null: none, or one that is gone) gets from [settings]: the project's provider
 * when it sets one, else the default, each falling back as [AppSettings.provider] does; the project's model when it
 * sets one there, else that provider's default model. Null with no provider at all.
 */
internal fun inheritedModel(settings: AppSettings, project: Project?): TaskModel? {
    val projectProvider = project?.providerId
    val provider = settings.provider(projectProvider ?: settings.defaultProviderId) ?: return null
    val projectModel = project?.model?.trim()?.takeIf { projectProvider != null && it.isNotEmpty() }
    return TaskModel(provider, projectModel ?: provider.model, project.takeIf { projectModel != null })
}

/** [inheritedModel] for [task] among [projects]. */
internal fun inheritedModel(task: ScheduledTask, settings: AppSettings, projects: List<Project>): TaskModel? {
    val projectId = taskProjectId(task)
    return inheritedModel(settings, projectId?.let { id -> projects.firstOrNull { it.id == id } })
}

/** This model's retirement on its provider at [now], any phase; null when it isn't retiring there. */
internal fun TaskModel.retirement(now: Instant): TaskRetirement? {
    val status = ModelRetirements.status(provider, now, model) ?: return null
    return TaskRetirement(status, model, provider.name, project?.name, canSwitch = status.retirement.replacement != null && (project != null || !provider.addressUnconfirmed))
}
