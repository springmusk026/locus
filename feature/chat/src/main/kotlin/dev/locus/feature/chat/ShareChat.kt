package dev.locus.feature.chat

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.designsystem.DateSkeleton
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.formatDateTime
import dev.locus.core.designsystem.localizedToolLabel
import dev.locus.core.designsystem.settingsPath
import dev.locus.core.designsystem.titleRes
import dev.locus.core.integrations.publish.AiXmp
import dev.locus.core.model.SettingsDestination
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.data.export.ShareScrub
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusFeedback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Starts publishing the chat on screen as a web page (docs/design/publish.md); null hides the option. */
internal val LocalChatPublish = androidx.compose.runtime.staticCompositionLocalOf<(() -> Unit)?> { null }

internal enum class ExportFormat(val label: String, val extension: String, val mimeType: String, @StringRes val note: Int) {
    Markdown("Markdown", "md", "text/markdown", R.string.chat_share_markdown_note),
    Pdf("PDF", "pdf", "application/pdf", R.string.chat_share_pdf_note),
}

/**
 * The chat's top-bar Share chat button (its only action, so no menu): Markdown or PDF of the branch
 * on screen, shared through the share sheet (from the app cache, via a FileProvider) or saved into
 * the workspace. [onSaveToWorkspace] copies a file into the workspace and returns its workspace path.
 */
@Composable
internal fun ShareChatButton(
    title: String,
    startedAt: Long,
    items: List<ChatItem>,
    onSaveToWorkspace: suspend (name: String, file: File) -> String,
    /** Who wrote the replies, when not Locus (a coding agent's chat: "Claude Code"). */
    replier: String? = null,
    /** The chat's id, for its folder in cache/exports (#713); null where the caller has none. */
    chatId: String? = null,
    /**
     * The items as they stand when Share is tapped, the reply being written included; [items] when null. It may read
     * files (an agent chat's full texts, #677), so it suspends, and the sheet's buttons wait for it.
     */
    itemsNow: (suspend () -> List<ChatItem>)? = null,
) {
    var sheet by remember { mutableStateOf(false) }
    IconButton(onClick = { sheet = true }, enabled = items.isNotEmpty()) { Icon(LocusIcons.Share, contentDescription = stringResource(R.string.chat_share_title)) }
    val load by rememberUpdatedState(itemsNow)
    val shown by rememberUpdatedState(items)
    SheetWhen(sheet) {
        // Taken once, as the sheet opens: what's shared doesn't shift under the user while the reply goes on.
        val shared by produceState(if (itemsNow == null) items else null) {
            // A failure shares what the screen shows rather than leaving the buttons waiting.
            load?.let { value = runCatching { it() }.onFailure { e -> if (e is kotlinx.coroutines.CancellationException) throw e }.getOrElse { shown } }
        }
        ShareChatSheet(title, startedAt, shared, onSaveToWorkspace, replier, chatId, onDismiss = { sheet = false })
    }
}

@Composable
internal fun ShareChatSheet(
    title: String,
    startedAt: Long,
    /** Null while they're being read: the buttons wait. */
    items: List<ChatItem>?,
    onSaveToWorkspace: suspend (name: String, file: File) -> String,
    replier: String?,
    chatId: String?,
    onDismiss: () -> Unit,
    /** What the export is scrubbed with, read once as the sheet opens; tests give their own. */
    readScrub: suspend (Context) -> ShareScrub = ::exportScrub,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    // The screen's host outlives the sheet, so a message still shows once the sheet has closed.
    val feedback = Locus.feedback
    var busy by remember { mutableStateOf(false) }
    // The buttons wait for it, so what the sheet says about the saved keys is what the file is made with.
    val scrub = rememberScrub(readScrub)
    val ready = !busy && items != null && scrub != null
    fun run(format: ExportFormat, save: Boolean) {
        val shared = items ?: return
        val scrubber = scrub?.scrubber ?: return
        busy = true
        scope.launch {
            val file = runCatching { exportFile(context, title, startedAt, shared, format, replier, scrubber = scrubber, chatId = chatId) }.getOrNull()
            when {
                file == null -> feedback.show(resources.getString(R.string.chat_share_make_failed, format.label), Tone.Critical)
                save -> runCatching { onSaveToWorkspace(file.name, file) }
                    .onSuccess { feedback.show(resources.getString(R.string.chat_share_saved, it), Tone.Live) }
                    .onFailure { feedback.show(resources.getString(R.string.chat_share_save_failed), Tone.Critical) }
                else -> share(context, file, format, title, feedback)
            }
            busy = false
            // Closed either way, so the message isn't left under the sheet's scrim.
            onDismiss()
        }
    }
    LocusSheet(
        title = stringResource(R.string.chat_share_title),
        subtitle = stringResource(R.string.chat_share_subtitle),
        onDismiss = onDismiss,
    ) {
        KeysNotReadNote(scrub)
        ExportFormat.entries.forEach { format ->
            Column {
                Text(format.label, style = LocusType.stateTitle)
                SupportingText(stringResource(format.note))
                // Pulled back by the buttons' own padding, so their labels start on the text's edge.
                Row(Modifier.offset(x = -Spacing.md), horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    TextButton(onClick = { run(format, save = false) }, enabled = ready) { Text(stringResource(R.string.chat_share_share)) }
                    TextButton(onClick = { run(format, save = true) }, enabled = ready) { Text(stringResource(R.string.chat_share_save)) }
                }
            }
        }
        // Publish to your own host (docs/design/publish.md): the chat screen provides it.
        LocalChatPublish.current?.let { publish ->
            Column {
                Text(stringResource(R.string.chat_share_publish_title), style = LocusType.stateTitle)
                SupportingText(stringResource(R.string.chat_share_publish_note))
                Row(Modifier.offset(x = -Spacing.md)) {
                    TextButton(onClick = { onDismiss(); publish() }, enabled = !busy) { Text(stringResource(R.string.chat_share_publish)) }
                }
            }
        }
    }
}

/**
 * Writes the export to cache/exports, in [chatId]'s folder there when the chat is known (old exports are cleared after
 * an hour; deleting the chat clears its older ones, #713), scrubbed with the vault's values and the scrubber's
 * patterns ([exportScrub]). Share and Save to workspace both start here.
 */
internal suspend fun exportFile(
    context: Context,
    title: String,
    startedAt: Long,
    items: List<ChatItem>,
    format: ExportFormat,
    replier: String? = null,
    /** The file's name; several chats exported together get distinct ones. */
    name: String = ChatExport.fileName(title, startedAt, format.extension),
    /** What it is scrubbed with: the sheet's [exportScrub], read once also for several chats. */
    scrubber: SecretScrubber,
    /** The chat's id, for its folder; null puts the file in cache/exports itself. */
    chatId: String? = null,
): File {
    return withContext(Dispatchers.IO) {
        val markdown = ChatExport.markdown(title, startedAt, items, words = exportWords(context, replier), scrubber = scrubber)
        val file = File(exportsDir(context, chatId), name)
        when (format) {
            ExportFormat.Markdown -> file.writeText(markdown)
            ExportFormat.Pdf -> file.outputStream().use { ChatPdf.write(markdown, it, ai = ChatExport.hasAiText(items)) }
        }
        file
    }
}

/**
 * The export's words in the app's language ([context]'s resources), its date on the phone's 12/24-hour
 * clock: the same strings the chat and the published page use where they say the same thing.
 */
internal fun exportWords(context: Context, replier: String? = null): ExportWords {
    val res = context.resources
    val locale = res.configuration.locales[0]
    return ExportWords(
        untitled = res.getString(R.string.chat_export_untitled),
        dated = res.getString(R.string.chat_export_dated),
        undated = res.getString(R.string.chat_export_undated),
        ai = res.getString(R.string.chat_publish_page_ai),
        speaker = res.getString(R.string.chat_export_speaker),
        you = res.getString(R.string.chat_publish_page_you),
        locus = replier ?: res.getString(R.string.chat_publish_page_locus),
        attached = res.getString(R.string.chat_publish_page_attached),
        summarised = res.getString(R.string.chat_export_summarised),
        ranAnyway = res.getString(R.string.chat_export_ran_anyway),
        approved = res.getString(R.string.chat_export_approved),
        plan = res.getString(R.string.chat_publish_page_plan),
        sent = res.getString(R.string.chat_export_sent),
        providerDraft = res.getString(R.string.chat_export_provider_draft),
        modelsPage = settingsPath(res, SettingsDestination.Models),
        taskDraft = res.getString(R.string.chat_export_task_draft),
        followUp = res.getString(R.string.chat_note_follow_up),
        nothingNew = res.getString(R.string.chat_follow_up_no_news_note),
        followUpSet = res.getString(R.string.chat_export_follow_up_set),
        changed = res.getString(R.string.chat_export_changed),
        changedUndone = res.getString(R.string.chat_export_changed_undone),
        failed = res.getString(R.string.chat_export_step_failed),
        notRun = res.getString(R.string.chat_export_step_not_run),
        typed = res.getString(R.string.chat_export_typed),
        type = res.getString(R.string.chat_export_type),
        field = res.getString(R.string.chat_export_field),
        date = { millis, zone -> formatDateTime(context, millis, DateSkeleton.FULL_DATE_TIME, zone) },
        tool = { name, args, done -> localizedToolLabel(res, name, args, done) },
        check = { res.getString(it.titleRes()).lowercase(locale) },
        change = { changeSummary(res, it) },
        receipt = { receiptExportText(res, it) },
    )
}

private fun share(context: Context, file: File, format: ExportFormat, title: String, feedback: LocusFeedback) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.exports", file)
    val send = Intent(Intent.ACTION_SEND).setType(format.mimeType)
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, title)
        // ClipData carries the read grant through the chooser to the target app.
        .also { it.clipData = ClipData.newRawUri(file.name, uri) }
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(send, null))
    } catch (_: ActivityNotFoundException) {
        feedback.show(context.getString(R.string.chat_share_no_app, format.label), Tone.Critical)
    }
}

/**
 * Shares a picture of an artifact preview (docs/design/artifacts.md) from cache/exports, in [chatId]'s folder there
 * (old copies are cleared, and the chat's when it is deleted, #713). With [ai] (a reply wrote the artifact) the file says
 * so to machines ([AiXmp]); the picture itself stays as it is.
 */
internal suspend fun shareArtifactImage(context: Context, name: String, png: ByteArray, feedback: LocusFeedback, chatId: String? = null, ai: Boolean = false) {
    val file = withContext(Dispatchers.IO) {
        File(exportsDir(context, chatId), name.replace(Regex("[^A-Za-z0-9._-]"), "_")).apply { writeBytes(if (ai) AiXmp.png(png) else png) }
    }
    sharePng(context, file, feedback)
}

/** Offers a PNG from cache/exports to the share sheet, through the exports FileProvider. */
internal fun sharePng(context: Context, file: File, feedback: LocusFeedback) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.exports", file)
    val send = Intent(Intent.ACTION_SEND).setType("image/png")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .also { it.clipData = ClipData.newRawUri(file.name, uri) }
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(send, null))
    } catch (_: ActivityNotFoundException) {
        feedback.show(context.getString(R.string.chat_share_no_app_picture), Tone.Critical)
    }
}

/**
 * Copies an export into the workspace's exports folder (Share's "Save to workspace"), under a name not yet taken,
 * never through a link a Linux program left at the name or on the way; returns its workspace path. Every chat's.
 * [origin]: what the chat had read, which the workspace remembers with the file ([dev.locus.core.data.agent.originOf]).
 */
internal suspend fun saveChatExport(files: dev.locus.core.agent.tools.Workspace, name: String, source: File, origin: dev.locus.core.agent.FileOrigin?): String = withContext(Dispatchers.IO) {
    val stem = name.substringBeforeLast('.')
    val extension = name.substringAfterLast('.', "")
    var target = files.resolve("exports/$name")
    var n = 2
    while (dev.locus.core.model.FileTrees.exists(target)) target = files.resolve("exports/$stem (${n++}).$extension")
    files.write(target, createNew = true, origin = origin) { out -> source.inputStream().use { it.copyTo(out) } }
    files.relative(target)
}
