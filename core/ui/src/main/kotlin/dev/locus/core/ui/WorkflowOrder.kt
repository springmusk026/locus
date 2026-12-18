package dev.locus.core.ui

import dev.locus.core.designsystem.displayOrder
import dev.locus.core.model.SavedWorkflow
import java.util.Locale

/**
 * Workflows as Library and the chat's picker list them: the built-in ones in their own order, then each
 * group of saved ones (shared, then each project's, in the order given) by name, the way [locale] orders
 * words. The store's order by name, which the agent's tools read, stays as it is.
 */
fun List<SavedWorkflow>.inDisplayOrder(locale: Locale = Locale.getDefault()): List<SavedWorkflow> {
    val (builtIn, saved) = partition { it.builtIn }
    val byTitle = displayOrder<SavedWorkflow>(locale) { it.workflow.name }
    return builtIn + saved.groupBy { it.projectId }.values.flatMap { it.sortedWith(byTitle) }
}
