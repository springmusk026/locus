package dev.locus.core.ui

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.toMutableStateList
import androidx.compose.runtime.toMutableStateMap
import dev.locus.core.model.WorkflowCheck
import dev.locus.core.model.WorkflowParam
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/*
 * The workflow editor's lists, kept through a rotation, a fold or a window resize (docs/design/adaptive-ready-tier3.md,
 * T-Config_State): each as JSON text in the saved state, which a Bundle holds as it is.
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

internal val AsksSaver: Saver<SnapshotStateMap<String, Boolean>, String> = Saver(
    save = { Json.encodeToString(it.toMap()) },
    restore = { Json.decodeFromString<Map<String, Boolean>>(it).toList().toMutableStateMap() },
)
