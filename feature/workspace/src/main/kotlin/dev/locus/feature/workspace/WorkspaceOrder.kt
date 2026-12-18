package dev.locus.feature.workspace

import dev.locus.core.data.repository.WorkspaceEntry
import dev.locus.core.designsystem.displayOrder
import java.util.Locale

/**
 * A folder's entries as Workspace lists them: folders first, then by name the way [locale] orders words
 * ("Árbol.md" before "zeta.md"). The agent's file tools keep their own order.
 */
internal fun List<WorkspaceEntry>.inListOrder(locale: Locale = Locale.getDefault()): List<WorkspaceEntry> =
    sortedWith(compareByDescending<WorkspaceEntry> { it.isDirectory }.then(displayOrder(locale) { it.name }))
