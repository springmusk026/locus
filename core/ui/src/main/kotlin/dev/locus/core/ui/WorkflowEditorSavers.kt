package dev.locus.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.toMutableStateList
import androidx.compose.runtime.toMutableStateMap
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.WorkflowCheck
import dev.locus.core.model.WorkflowParam
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/*
 * The workflow editor's lists, and what's filled in in a workflow's, research's or saved prompt's form, kept through a
 * rotation, a fold or a window resize (docs/design/adaptive-ready-tier3.md, T-Config_State): each as JSON text in the saved state, which a Bundle holds as it is.
 */

internal val ParamsSaver: Saver<SnapshotStateList<WorkflowParam>, String> = Saver(
    save = { Json.encodeToString(it.toList()) },
    restore = { Json.decodeFromString<List<WorkflowParam>>(it).toMutableStateList() },
)

internal val ChecksSaver: Saver<SnapshotStateList<WorkflowCheck>, String> = Saver(
    save = { Json.encodeToString(it.toList()) },
    restore = { Json.decodeFromString<List<WorkflowCheck>>(it).toMutableStateList() },
)

internal val NamesSaver: Saver<SnapshotStateList<String>, String> = Saver(
    save = { Json.encodeToString(it.toList()) },
    restore = { Json.decodeFromString<List<String>>(it).toMutableStateList() },
)

/** A form's values by input name. */
internal val ValuesSaver: Saver<SnapshotStateMap<String, String>, String> = Saver(
    save = { Json.encodeToString(it.toMap()) },
    restore = { Json.decodeFromString<Map<String, String>>(it).toStateMap() },
)

internal fun Map<String, String>.toStateMap(): SnapshotStateMap<String, String> = toList().toMutableStateMap()

/**
 * The values of the form [form] (its workflow's or prompt's id), which asks for [inputs]. The id is part of where they're
 * saved: after Android closed Locus, another form opened at the same place starts with its own values, not the ones left there.
 */
@Composable
internal fun rememberFormValues(form: String, inputs: List<WorkflowParam>, initial: Map<String, String> = emptyMap()): SnapshotStateMap<String, String> =
    key(form, inputs.map { it.name }) { rememberSaveable(inputs, saver = ValuesSaver) { startValues(inputs, initial).toStateMap() } }

/** A budget the user picked, or null for the depth's own. */
internal val BudgetSaver: Saver<TaskBudget?, String> = Saver(
    save = { Json.encodeToString<TaskBudget?>(it) },
    restore = { Json.decodeFromString<TaskBudget?>(it) },
)

internal val AsksSaver: Saver<SnapshotStateMap<String, Boolean>, String> = Saver(
    save = { Json.encodeToString(it.toMap()) },
    restore = { Json.decodeFromString<Map<String, Boolean>>(it).toList().toMutableStateMap() },
)
