package dev.locus.feature.chat

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.data.export.ShareScrub
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.core.ui.rememberUnlock
import kotlinx.coroutines.launch
import java.io.File

/**
 * Exports the chats selected in All chats (docs/design/chat-selection.md): one Markdown or PDF file per chat, the
 * same file a chat's own Share makes, shared together or saved into the workspace's `exports` folder. Locked chats
 * this session hasn't unlocked are left out, and the sheet says how many.
 */
@Composable
internal fun ExportChatsSheet(
    plan: ExportPlan,
    load: suspend (List<String>) -> List<ChatToExport>,
    /** Of these chats, those that may still be handed on: asked again once the files are made. */
    allowed: (Collection<String>) -> Set<String>,
    /** Copies a file into the workspace and returns its path; null where saving isn't offered. */
    onSave: (suspend (id: String, name: String, file: File) -> String)?,
    onDone: () -> Unit,
    onDismiss: () -> Unit,
    /** Asks for the device unlock so the locked chats can be included; null where that isn't possible. */
    onUnlock: (() -> Unit)? = null,
    /** What the exports are scrubbed with, read once as the sheet opens; tests give their own. */
    readScrub: suspend (Context) -> ShareScrub = ::exportScrub,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val feedback = Locus.feedback
    var busy by remember { mutableStateOf(false) }
    val count = plan.ids.size
    val scrub = rememberScrub(readScrub)
    val ready = !busy && count > 0 && scrub != null
    fun run(format: ExportFormat, save: Boolean) {
        val scrubber = scrub?.scrubber ?: return
        busy = true
        scope.launch {
            // runCatching: reading a chat fails in many ways (the database, a transcript); each is "couldn't make the export".
            val chats = runCatching { load(plan.ids) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(emptyList())
            val handed = handOn(context, feedback, chats, allowed, Export(format, scrubber), onSave.takeIf { save })
            busy = false
            if (handed) onDone()
            onDismiss()
        }
    }
    LocusSheet(
        title = pluralStringResource(R.plurals.chat_select_export_title, count, count),
        subtitle = if (count > 0) stringResource(R.string.chat_share_subtitle) else null,
        onDismiss = onDismiss,
        dismissible = !busy,
    ) {
        if (plan.lockedOut > 0) {
            WrappingStatusLine(
                if (count == 0) stringResource(R.string.chat_select_export_none) else pluralStringResource(R.plurals.chat_select_export_locked, plan.lockedOut, plan.lockedOut),
                Tone.Caution,
                maxLines = 4,
            )
            if (onUnlock != null) {
                // Pulled back by the button's own padding, like the format buttons below.
                TextButton(onClick = onUnlock, enabled = !busy, modifier = Modifier.offset(x = -Spacing.md)) { Text(stringResource(R.string.chat_select_export_unlock)) }
            }
        }
        if (count > 0) KeysNotReadNote(scrub)
        ExportFormat.entries.forEach { format ->
            Column {
                Text(format.label, style = LocusType.stateTitle)
                SupportingText(stringResource(format.note))
                // Pulled back by the buttons' own padding, so their labels start on the text's edge.
                Row(Modifier.offset(x = -Spacing.md), horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    TextButton(onClick = { run(format, save = false) }, enabled = ready) { Text(stringResource(R.string.chat_share_share)) }
                    if (onSave != null) {
                        TextButton(onClick = { run(format, save = true) }, enabled = ready) { Text(stringResource(R.string.chat_share_save)) }
                    }
                }
            }
        }
    }
}

/**
 * [ExportChatsSheet] for the selection, with an Unlock button while locked chats are left out: after the device
 * unlock those chats read as open, so [plan] (made from the rows as they are) takes them in. The view model checks
 * the lock again when the files are made and handed on, so nothing is exported while a chat is locked.
 */
@Composable
internal fun ExportSelectedChats(plan: ExportPlan, actions: HomeActions, canUnlock: Boolean, onDone: () -> Unit, onDismiss: () -> Unit) {
    val lock = actions.appLock
    val unlock = lock?.let { rememberUnlock(it, stringResource(R.string.chat_select_unlock_export)) }
    ExportChatsSheet(
        plan,
        load = actions.exportChats,
        allowed = actions.exportable,
        onSave = actions.onSaveExport,
        onDone = onDone,
        onDismiss = onDismiss,
        onUnlock = if (canUnlock && unlock != null) ({ unlock.launcher.launch() }) else null,
    )
}

/** How the files are made: their [format], and what they're scrubbed with. */
private class Export(val format: ExportFormat, val scrubber: SecretScrubber)

/**
 * Makes the files and shares them, or saves them with [save]; the outcome goes to [feedback]. True once something
 * was handed on. A chat locked while its file was made (Locus locked itself) isn't handed on.
 */
private suspend fun handOn(
    context: Context,
    feedback: LocusFeedback,
    chats: List<ChatToExport>,
    allowed: (Collection<String>) -> Set<String>,
    export: Export,
    save: (suspend (id: String, name: String, file: File) -> String)?,
): Boolean {
    val resources = context.resources
    val made = runCatching { exportAll(context, chats, export) }.getOrNull().orEmpty()
    val ok = allowed(made.map { it.first })
    val kept = made.filter { it.first in ok }
    val files = kept.map { it.second }
    when {
        files.isEmpty() -> feedback.show(resources.getString(R.string.chat_select_export_failed), Tone.Critical)
        save == null -> shareAll(context, files, export.format, feedback)
        else -> runCatching { kept.forEach { (id, file) -> save(id, file.name, file) } }
            .onSuccess { feedback.show(resources.getQuantityString(R.plurals.chat_select_saved, files.size, files.size), Tone.Live) }
            .onFailure { feedback.show(resources.getString(R.string.chat_share_save_failed), Tone.Critical) }
    }
    return files.isNotEmpty()
}

/** One file per chat in the app's cache, each in its own chat's folder (the root where the id is unknown), under names distinct within this export. */
private suspend fun exportAll(context: Context, chats: List<ChatToExport>, export: Export): List<Pair<String, File>> {
    val names = distinctNames(chats.map { ChatExport.fileName(it.title, it.startedAt, export.format.extension) })
    return chats.mapIndexed { i, c -> c.id to exportFile(context, c.title, c.startedAt, c.items, export.format, c.replier, names[i], export.scrubber, c.id.ifEmpty { null }) }
}

/** The files through the share sheet: one as a single file, several together. */
private fun shareAll(context: Context, files: List<File>, format: ExportFormat, feedback: LocusFeedback) {
    val uris = files.map { FileProvider.getUriForFile(context, "${context.packageName}.exports", it) }
    val send = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.single())
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList<Uri>(uris))
    }
    send.setType(format.mimeType)
        // ClipData carries the read grant for every file through the chooser to the target app.
        .also { intent -> intent.clipData = ClipData.newRawUri(files.first().name, uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } } }
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(send, null))
    } catch (_: ActivityNotFoundException) {
        feedback.show(context.getString(R.string.chat_share_no_app, format.label), Tone.Critical)
    }
}
