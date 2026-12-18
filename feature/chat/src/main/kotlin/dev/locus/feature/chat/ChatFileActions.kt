package dev.locus.feature.chat

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.locus.core.data.repository.AttachmentFiles
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.Tone
import dev.locus.core.markdown.files.OpenTarget
import dev.locus.core.markdown.files.openTargetFor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Opens a workspace file (its path relative to the workspace) in Locus's own viewer, the Workspace's;
 * back returns to the chat. Null where there's nowhere to go (previews); Open then uses another app.
 */
// Moved here with the file actions from SentFileCard.kt, where the baseline allowed it.
@Suppress("CompositionLocalAllowlist")
internal val LocalOpenWorkspaceFile = staticCompositionLocalOf<((String) -> Unit)?> { null }

/** Reaches the checked reader for Save, resolved only when a file is saved (previews have no app graph). */
@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface FileActionsEntryPoint {
    fun attachmentFiles(): AttachmentFiles
}

/** One thing a file row's menu (and TalkBack's actions for the row) can do. */
internal class FileMenuItem(val label: String, val run: () -> Unit)

/** What Open on a sent file does. */
internal sealed interface SentFileOpen {
    /** Locus's viewer, on this workspace-relative path. */
    data class InApp(val relativePath: String) : SentFileOpen

    /** Android's "Open with" for the file: Locus has no viewer for it, or none is reachable here. */
    data object OtherApp : SentFileOpen
}

/**
 * Open goes to Locus's own viewer for every type it can show ([openTargetFor]), and to another app
 * only when nothing in Locus fits or [inAppAvailable] is false.
 */
internal fun sentFileOpen(info: SentFileInfo, inAppAvailable: Boolean): SentFileOpen =
    if (inAppAvailable && openTargetFor(info.name, info.mimeType) == OpenTarget.InApp) SentFileOpen.InApp(info.relativePath) else SentFileOpen.OtherApp

/**
 * What a file row can do ([ChatFilesGroup]): Open (Locus's viewer when it can show the file, another app
 * otherwise), Open with another app, Share, Save to the phone's storage through the system picker, and
 * Copy path. Other apps get the file through the workspace DocumentsProvider (`<package>.workspace`,
 * which has grantUriPermissions) with a one-off read grant, so no FileProvider is needed.
 */
internal class FileActions(
    val open: (SentFileInfo) -> Unit,
    val openWith: (SentFileInfo) -> Unit,
    val share: (SentFileInfo) -> Unit,
    val save: (SentFileInfo) -> Unit,
    val copyPath: (String) -> Unit,
    /** Whether Open stays in Locus for this file, so "Open with another app" is a step of its own. */
    val opensInApp: (SentFileInfo) -> Boolean,
)

@Composable
internal fun rememberFileActions(): FileActions {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val feedback = Locus.feedback
    val openInApp = LocalOpenWorkspaceFile.current
    // One picker for the list: the file being saved waits here while the picker is up, saved with the
    // screen, so the answer still finds it after a rotation or the app being killed behind the picker.
    var pending by rememberSaveable(stateSaver = PendingSaver) { mutableStateOf<SentFileInfo?>(null) }
    val save = rememberLauncherForActivityResult(SaveAs) { target ->
        val info = pending
        pending = null
        if (target != null && info != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                // Read without following a link Linux put at the name or swapped in (#597); a refusal removes the empty document.
                runCatching {
                    val files = EntryPointAccessors.fromApplication(context.applicationContext, FileActionsEntryPoint::class.java).attachmentFiles()
                    val resolver = context.contentResolver
                    files.saveOut(File(info.absolutePath), { resolver.openOutputStream(target) }) { DocumentsContract.deleteDocument(resolver, target) }
                }.getOrDefault(false)
            }
            if (ok) feedback.show(resources.getString(R.string.chat_sentfile_saved, info.name)) else feedback.show(resources.getString(R.string.chat_sentfile_save_failed, info.name), Tone.Critical)
        }
    }
    return FileActions(
        open = { open(context, it, openInApp, feedback) },
        openWith = { openWith(context, it, feedback) },
        share = { share(context, it, feedback) },
        save = { info -> pending = info; save.launch(info) },
        copyPath = rememberCopyPath(),
        opensInApp = { sentFileOpen(it, openInApp != null) is SentFileOpen.InApp },
    )
}

/** Copy path for a file row (a reply's files, a turn's changes): the whole path, as the agent named it, on the clipboard. */
@Composable
internal fun rememberCopyPath(): (String) -> Unit {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val feedback = Locus.feedback
    val clipboard = LocalClipboard.current
    return { path ->
        scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(resources.getString(R.string.chat_files_path_clip), path))) }
        // Android 13 and later confirm a copy themselves; a second message would say it twice.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) feedback.show(resources.getString(R.string.chat_files_path_copied))
    }
}

/** A file waiting for the save picker's answer, as plain values a saved state can hold. */
private val PendingSaver = androidx.compose.runtime.saveable.Saver<SentFileInfo?, ArrayList<String>>(
    save = { it?.let { f -> arrayListOf(f.name, f.size.toString(), f.absolutePath, f.mimeType, f.relativePath) } },
    restore = { v -> SentFileInfo(v[0], v[1].toLong(), v[2], v[3], v[4]) },
)

/** The system's "save as" picker for a file, with its own type and name (one picker serves every row). */
private object SaveAs : ActivityResultContract<SentFileInfo, Uri?>() {
    override fun createIntent(context: Context, input: SentFileInfo): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(input.mimeType).putExtra(Intent.EXTRA_TITLE, input.name)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = intent?.data.takeIf { resultCode == android.app.Activity.RESULT_OK }
}

/** The file as a content URI from the workspace DocumentsProvider; its document id is the relative path. */
private fun uriFor(context: Context, info: SentFileInfo): Uri =
    DocumentsContract.buildDocumentUri("${context.packageName}.workspace", info.relativePath)

private fun open(context: Context, info: SentFileInfo, openInApp: ((String) -> Unit)?, feedback: LocusFeedback) {
    when (val target = sentFileOpen(info, openInApp != null)) {
        is SentFileOpen.InApp -> openInApp?.invoke(target.relativePath)
        SentFileOpen.OtherApp -> openWith(context, info, feedback)
    }
}

/** Android's "Open with" for the file, with a one-off read grant. */
internal fun openWith(context: Context, info: SentFileInfo, feedback: LocusFeedback) {
    val uri = uriFor(context, info)
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, info.mimeType).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(view)
    } catch (_: ActivityNotFoundException) {
        feedback.show(context.getString(R.string.chat_sentfile_no_app_open, info.name), Tone.Caution)
    }
}

private fun share(context: Context, info: SentFileInfo, feedback: LocusFeedback) {
    val uri = uriFor(context, info)
    val send = Intent(Intent.ACTION_SEND).setType(info.mimeType)
        .putExtra(Intent.EXTRA_STREAM, uri)
        // ClipData carries the read grant through the chooser to the target app.
        .also { it.clipData = ClipData.newRawUri(info.name, uri) }
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(send, null))
    } catch (_: ActivityNotFoundException) {
        feedback.show(context.getString(R.string.chat_sentfile_no_app_share, info.name), Tone.Caution)
    }
}

/** A small decode: bounds first, then a power-of-two sample down to roughly [target] px on the long side. */
internal fun decodeThumb(path: String, target: Int): ImageBitmap? = runCatching {
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeFile(path, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= target) sample *= 2
    android.graphics.BitmapFactory.decodeFile(path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
}.getOrNull()
