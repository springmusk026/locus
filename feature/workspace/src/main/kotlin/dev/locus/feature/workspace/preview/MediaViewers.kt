package dev.locus.feature.workspace.preview

import dev.locus.core.markdown.files.extensionOf
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.SurfaceHolder
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.viewinterop.AndroidView
import dev.locus.core.data.speech.VoiceFocus
import dev.locus.core.designsystem.FileTypeIcon
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.feature.workspace.R
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import androidx.compose.runtime.saveable.rememberSaveable

// ---------------------------------------------------------------------------------------------
// Sharing and opening in other apps
// ---------------------------------------------------------------------------------------------

/**
 * The file as a content URI from the workspace DocumentsProvider (`<package>.workspace`, which has
 * grantUriPermissions; its document id is the workspace-relative path), so other apps get a one-off
 * read grant and no FileProvider is needed. Same approach as the chat's file list (ChatFileActions).
 */
internal fun workspaceUri(context: Context, relativePath: String): Uri =
    DocumentsContract.buildDocumentUri("${context.packageName}.workspace", relativePath)

/** [feedback] hears when no app can take the file: the screen's host (`Locus.feedback`), never a Toast. */
internal fun openWith(context: Context, file: OpenFile, feedback: LocusFeedback) {
    val uri = file.contentUri?.let(Uri::parse) ?: workspaceUri(context, file.path)
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeTypeFor(file.name, file.kind)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(view, UiText.Res(R.string.workspace_preview_open_chooser, file.name).asString(context)))
    } catch (_: ActivityNotFoundException) {
        feedback.show(UiText.Res(R.string.workspace_preview_no_app_open, file.name).asString(context), Tone.Caution)
    }
}

internal fun share(context: Context, file: OpenFile, feedback: LocusFeedback) {
    val uri = file.contentUri?.let(Uri::parse) ?: workspaceUri(context, file.path)
    val send = Intent(Intent.ACTION_SEND).setType(mimeTypeFor(file.name, file.kind))
        .putExtra(Intent.EXTRA_STREAM, uri)
        // ClipData carries the read grant through the chooser to the target app.
        .also { it.clipData = ClipData.newRawUri(file.name, uri) }
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(send, null))
    } catch (_: ActivityNotFoundException) {
        feedback.show(UiText.Res(R.string.workspace_preview_no_app_share, file.name).asString(context), Tone.Caution)
    }
}

/** The most text Copy text puts on the clipboard: Android passes it between apps in a buffer of about 1 MB, two bytes a character. */
internal const val MAX_COPY_CHARS = 200_000

/** Copies the open file's text, all of it or nothing: a file only partly loaded, or too big for the clipboard, offers Share instead. */
internal fun copyText(context: Context, file: OpenFile, feedback: LocusFeedback) {
    val text = file.text ?: return
    val copied = !file.truncated && text.length <= MAX_COPY_CHARS &&
        runCatching { context.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(file.name, text)) }.isSuccess
    if (!copied) {
        feedback.show(
            UiText.Res(R.string.workspace_files_copy_too_big, file.name).asString(context), Tone.Caution,
            action = context.getString(R.string.workspace_files_share), onAction = { share(context, file, feedback) },
        )
    } else if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
        // Android 13 and later confirm a copy themselves.
        feedback.show(context.getString(R.string.workspace_files_copied))
    }
}

internal fun sizeAndDate(context: Context, file: OpenFile): String =
    UiText.Res(
        R.string.workspace_preview_size_and_date,
        Formatter.formatShortFileSize(context, file.size),
        DateUtils.formatDateTime(context, file.modified, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH),
    ).asString(context)

// ---------------------------------------------------------------------------------------------
// Info card for files with no built-in viewer
// ---------------------------------------------------------------------------------------------

@Composable
internal fun FileInfoCard(file: OpenFile, onExport: () -> Unit, modifier: Modifier = Modifier, note: String? = null) {
    val context = LocalContext.current
    val feedback = Locus.feedback
    Column(
        modifier.fillMaxSize().padding(Spacing.xxl),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FileTypeIcon(file.name, isDirectory = false, size = IconSize.hero)
        Text(file.name, style = LocusType.stateTitle, textAlign = TextAlign.Center, modifier = Modifier.padding(top = Spacing.lg))
        SupportingText(
            listOf(kindLabel(file), sizeAndDate(context, file)).joinToString(" · "),
            style = LocusType.mono,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = Spacing.xs),
        )
        SupportingText(
            note ?: stringResource(R.string.workspace_preview_no_viewer),
            style = LocusType.rowSupporting,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = Spacing.md).widthIn(max = Sizes.readable),
        )
        // Wraps instead of breaking a label mid-word on a narrow phone or at a large font.
        @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
        androidx.compose.foundation.layout.FlowRow(
            Modifier.padding(top = Spacing.xl),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            FilledTonalButton(onClick = { openWith(context, file, feedback) }) { Text(stringResource(R.string.workspace_preview_open_with)) }
            OutlinedButton(onClick = { share(context, file, feedback) }) { Text(stringResource(R.string.workspace_preview_share)) }
            OutlinedButton(onClick = onExport) { Text(stringResource(R.string.workspace_preview_export)) }
        }
    }
}

@Composable
private fun kindLabel(file: OpenFile): String {
    val ext = extensionOf(file.name)
    return when (ext) {
        "apk", "aab", "apks", "xapk" -> stringResource(R.string.workspace_preview_kind_apk)
        "zip", "tar", "gz", "tgz", "bz2", "xz", "zst", "7z", "rar", "lz4", "jar", "aar" -> stringResource(R.string.workspace_preview_kind_archive, ext.uppercase())
        "doc", "docx", "odt", "rtf" -> stringResource(R.string.workspace_preview_kind_document)
        "xls", "xlsx", "ods" -> stringResource(R.string.workspace_preview_kind_spreadsheet)
        "ppt", "pptx", "odp" -> stringResource(R.string.workspace_preview_kind_presentation)
        "ttf", "otf", "woff", "woff2" -> stringResource(R.string.workspace_preview_kind_font)
        "" -> stringResource(R.string.workspace_preview_kind_file)
        else -> ext.uppercase()
    }
}

// ---------------------------------------------------------------------------------------------
// Video and audio
// ---------------------------------------------------------------------------------------------

/**
 * Audio focus for a file the user plays: [start] and [pause] are its player's. A reply being read aloud, or another app's
 * music, pauses while it plays and goes on after. A call, or anything else that takes the sound for a moment, pauses the
 * file, and it goes on after that; other music, and unplugged headphones, pause it until the user plays it again.
 */
internal class FileSound(context: Context, private val start: () -> Unit, private val pause: () -> Unit) {
    private var waiting = false
    private val focus = VoiceFocus(context, media = true, quietWhenUnplugged = true, gained = ::goOn) { transient ->
        waiting = transient
        pause()
        if (!transient) end()
    }

    private fun goOn() {
        if (!waiting) return
        waiting = false
        start()
    }

    /** During a call it waits for the end of it. */
    fun play() {
        waiting = false
        focus.request()
        if (!waiting) start()
    }

    /** The user's pause. */
    fun stop() {
        end()
        pause()
    }

    /** It ended, or its screen goes. */
    fun end() {
        waiting = false
        focus.abandon()
    }
}

/** A VideoView that has the sound only while it plays: Android's own takes it for good as soon as a file is opened. */
internal class SoundVideoView(context: Context) : VideoView(context) {
    private val sound = FileSound(context.applicationContext, start = { super.start() }, pause = { super.pause() })

    init {
        setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE)
        setOnCompletionListener { sound.end() }
        // Off screen the player is let go of, without a word to the view.
        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = Unit
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = sound.end()
        })
    }

    override fun start() = sound.play()

    override fun pause() = sound.stop()

    override fun stopPlayback() {
        sound.end()
        super.stopPlayback()
    }
}

/** A VideoView with the platform MediaController (play/pause/seek); starts paused on the first frame. */
@Composable
internal fun VideoPlayer(file: File, modifier: Modifier = Modifier) {
    var failed by remember(file) { mutableStateOf(false) }
    if (failed) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            SupportingText(stringResource(R.string.workspace_preview_video_failed), style = LocusType.rowSupporting)
        }
        return
    }
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AndroidView(
            modifier = Modifier.fillMaxWidth(),
            factory = { ctx ->
                SoundVideoView(ctx).apply {
                    val controller = MediaController(ctx)
                    controller.setAnchorView(this)
                    setMediaController(controller)
                    setOnPreparedListener { seekTo(1); controller.show(0) }
                    setOnErrorListener { _, _, _ -> failed = true; true }
                    setVideoPath(file.absolutePath)
                }
            },
            onRelease = { it.stopPlayback() },
        )
    }
}

/**
 * A MediaPlayer with play/pause and a seek bar. Released when the screen goes away. The file is opened
 * off the main thread (setDataSource reads it), and where it was and whether it was playing are saved,
 * so turning the phone carries on from the same place instead of starting over.
 */
@Composable
internal fun AudioPlayer(file: File, modifier: Modifier = Modifier) {
    var prepared by remember(file) { mutableStateOf(false) }
    var failed by remember(file) { mutableStateOf(false) }
    var playing by rememberSaveable(file.path) { mutableStateOf(false) }
    var duration by remember(file) { mutableIntStateOf(0) }
    var position by rememberSaveable(file.path) { mutableFloatStateOf(0f) }
    var dragging by remember(file) { mutableStateOf(false) }
    var player by remember(file) { mutableStateOf<MediaPlayer?>(null) }
    val io = LocalPreviewDispatchers.current.io
    val context = LocalContext.current.applicationContext
    val sound = remember(file) {
        FileSound(
            context,
            start = { player?.start(); playing = true },
            // Only one that plays: MediaPlayer takes a pause before that for an error.
            pause = { player?.takeIf { it.isPlaying }?.pause(); playing = false },
        )
    }
    DisposableEffect(sound) { onDispose { sound.end() } }
    LaunchedEffect(file) {
        var made: MediaPlayer? = null
        try {
            // Made on a thread without a Looper, its callbacks come on the main one.
            val ready = withContext(io) { MediaPlayer().also { made = it; it.setDataSource(file.absolutePath) } }
            ready.setOnPreparedListener {
                duration = it.duration
                if (position > 0f) it.seekTo(position.toInt())
                if (playing) sound.play()
                prepared = true
            }
            ready.setOnCompletionListener { playing = false; position = 0f; it.seekTo(0); sound.end() }
            ready.setOnErrorListener { _, _, _ -> failed = true; playing = false; sound.end(); true }
            ready.prepareAsync()
            player = ready
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            player = null
            made?.release()
        }
    }
    LaunchedEffect(player, prepared, playing) {
        val p = player ?: return@LaunchedEffect
        while (playing && prepared) {
            if (!dragging) position = runCatching { p.currentPosition.toFloat() }.getOrDefault(position)
            delay(250)
        }
    }
    Column(
        modifier.fillMaxSize().padding(Spacing.xxl),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FileTypeIcon(file.name, isDirectory = false, size = IconSize.hero)
        Text(file.name, style = LocusType.stateTitle, textAlign = TextAlign.Center, modifier = Modifier.padding(top = Spacing.lg))
        if (failed) {
            SupportingText(stringResource(R.string.workspace_preview_audio_failed), style = LocusType.rowSupporting, modifier = Modifier.padding(top = Spacing.md))
            return@Column
        }
        Slider(
            value = position,
            onValueChange = { dragging = true; position = it },
            onValueChangeFinished = { player?.seekTo(position.toInt()); dragging = false },
            valueRange = 0f..duration.coerceAtLeast(1).toFloat(),
            enabled = prepared,
            modifier = Modifier.widthIn(max = Sizes.readable).padding(top = Spacing.xl),
        )
        SupportingText(
            stringResource(R.string.workspace_preview_progress, DateUtils.formatElapsedTime(position.toLong() / 1000), DateUtils.formatElapsedTime(duration.toLong() / 1000)),
            style = LocusType.mono,
        )
        FilledTonalButton(
            onClick = { if (playing) sound.stop() else sound.play() },
            enabled = prepared,
            modifier = Modifier.padding(top = Spacing.lg),
        ) {
            if (!playing) Icon(LocusIcons.Play, contentDescription = null, modifier = Modifier.padding(end = Spacing.xs))
            Text(stringResource(if (playing) R.string.workspace_preview_pause else R.string.workspace_preview_play))
        }
    }
}
