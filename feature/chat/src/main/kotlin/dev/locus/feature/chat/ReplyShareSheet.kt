package dev.locus.feature.chat

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.data.export.ShareScrub
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Stroke
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.integrations.publish.AiXmp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * What "Share as Markdown" does for [text]: the menu's item and TalkBack's action both call it. Remembered by the
 * reply, not its menu: the vault is read before the chooser opens, and the menu has closed by then.
 */
@Composable
internal fun rememberShareReplyMarkdown(text: String): () -> Unit {
    val context = LocalContext.current
    val feedback = Locus.feedback
    val scope = rememberCoroutineScope()
    return remember(context, text, feedback, scope) { { scope.launch { shareReplyMarkdown(context, text, feedback) } } }
}

/** Share as Markdown and Share as image, in a reply's More menu; [onImage] opens the picture's sheet. */
// Menu entries: both go straight into the reply menu's own column, as HistoryMenuItems does.
@Suppress("MultipleEmitters")
@Composable
internal fun ShareReplyMenuItems(text: String, shareMarkdown: () -> Unit, close: () -> Unit, onImage: () -> Unit) {
    val enabled = text.isNotBlank()
    DropdownMenuItem(
        text = { Text(stringResource(R.string.chat_share_reply_markdown)) },
        leadingIcon = { Icon(LocusIcons.Share, null) },
        enabled = enabled,
        onClick = { close(); shareMarkdown() },
    )
    DropdownMenuItem(
        text = { Text(stringResource(R.string.chat_share_reply_image)) },
        leadingIcon = { Icon(LocusIcons.Image, null) },
        enabled = enabled,
        onClick = { close(); onImage() },
    )
}

/**
 * Previews the share card and shares it as a PNG. A reply too long or too tall for one picture offers Markdown instead.
 * The card is drawn into [layer] as it shows, so the picture is what the preview is. [chatId] is the reply's chat, when
 * known, for its folder in cache/exports.
 */
@Composable
internal fun ShareReplyImageSheet(
    text: String,
    onDismiss: () -> Unit,
    chatId: String? = null,
    /** What the picture is scrubbed with; tests give their own. */
    readScrub: suspend (Context) -> ShareScrub = ::exportScrub,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    // The screen's host outlives the sheet, so a message still shows once the sheet has closed.
    val feedback = Locus.feedback
    val layer = rememberGraphicsLayer()
    // The vault's scrubber, read once as the sheet opens; the picture can't be shared until it's here.
    val scrub = rememberScrub(readScrub)
    var heightPx by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    // Kept once seen, so the sheet doesn't flip between the card and the note.
    var tooTall by remember(text) { mutableStateOf(false) }
    // The picture couldn't be made: the sheet stays open and offers Markdown instead.
    var failed by remember(text) { mutableStateOf(false) }
    val markdownOnly = tooTall || failed || remember(text) { ReplyShare.tooLongForImage(text) }
    fun share() {
        busy = true
        scope.launch {
            val file = try {
                writeReplyPng(context, layer, chatId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") _: Throwable) {
                // Out of memory included: a picture this big is given up, not the app.
                null
            }
            busy = false
            if (file == null) {
                feedback.show(resources.getString(R.string.chat_share_reply_failed), Tone.Critical)
                failed = true
            } else {
                sharePng(context, file, feedback)
                onDismiss()
            }
        }
    }
    LocusSheet(
        title = stringResource(R.string.chat_share_reply_image),
        subtitle = stringResource(R.string.chat_share_reply_image_note),
        onDismiss = onDismiss,
        action = stringResource(if (markdownOnly) R.string.chat_share_reply_markdown else R.string.chat_share_reply_share),
        actionEnabled = markdownOnly || pictureReady(heightPx, busy, scrub),
        onAction = if (markdownOnly) {
            { scope.launch { shareReplyMarkdown(context, text, feedback); onDismiss() } }
        } else {
            { share() }
        },
    ) {
        if (markdownOnly) {
            SupportingText(stringResource(if (failed) R.string.chat_share_reply_failed_note else R.string.chat_share_reply_too_long))
        } else {
            KeysNotReadNote(scrub)
            ReplyShareCard(
                text,
                scrubber = scrub?.scrubber,
                modifier = Modifier
                    .onSizeChanged {
                        heightPx = it.height
                        if (!ReplyShare.fitsImage(it.width, it.height)) tooTall = true
                    }
                    .drawWithContent {
                        layer.record { this@drawWithContent.drawContent() }
                        drawLayer(layer)
                    },
            )
        }
    }
}

/** The picture can be shared: laid out, not being written, and the vault's scrubber is read. */
private fun pictureReady(heightPx: Int, busy: Boolean, scrub: ShareScrub?) = heightPx > 0 && !busy && scrub != null

/**
 * The card the picture shows: the reply as the chat draws it, scrubbed with [scrubber] (the vault's, when shared; the
 * patterns alone until it's read), on the theme's background, with a quiet footer that says an AI wrote it.
 */
@Composable
internal fun ReplyShareCard(text: String, modifier: Modifier = Modifier, scrubber: SecretScrubber? = null) {
    val resources = LocalResources.current
    val markdown = remember(text, resources, scrubber) {
        ReplyShare.forImage(text, scrubber ?: ChatExport.PATTERNS_ONLY) { alt ->
            if (alt.isBlank()) resources.getString(R.string.chat_share_reply_image_skipped)
            else resources.getString(R.string.chat_share_reply_image_skipped_alt, alt)
        }
    }
    // Opaque, so the PNG has no transparent parts; a Surface so the text takes the theme's content colour.
    Surface(modifier, color = MaterialTheme.colorScheme.background) {
        Column(Modifier.padding(Spacing.lg)) {
            ShareMarkdown(markdown)
            HorizontalDivider(Modifier.padding(vertical = Spacing.md), thickness = Stroke.hairline, color = MaterialTheme.colorScheme.outlineVariant)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Icon(
                    painterResource(dev.locus.core.ui.R.drawable.ui_locus_mark),
                    contentDescription = null,
                    modifier = Modifier.size(IconSize.small),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SupportingText(stringResource(R.string.chat_share_reply_footer))
            }
        }
    }
}

/** Draws [layer] into a PNG in cache/exports, in [chatId]'s folder when the reply's chat is known, marked as AI-written ([AiXmp]), and returns it. */
private suspend fun writeReplyPng(context: android.content.Context, layer: GraphicsLayer, chatId: String?): File {
    val drawn = layer.toImageBitmap().asAndroidBitmap()
    return withContext(Dispatchers.IO) {
        // A hardware bitmap can't be compressed: copied off the main thread, and freed whatever happens.
        val bitmap = if (drawn.config == Bitmap.Config.HARDWARE) checkNotNull(drawn.copy(Bitmap.Config.ARGB_8888, false)) else drawn
        try {
            val file = File(exportsDir(context, chatId), ReplyShare.fileName(System.currentTimeMillis()))
            val png = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, png)) { "PNG not written" }
            file.writeBytes(AiXmp.png(png.toByteArray()))
            file
        } finally {
            if (bitmap !== drawn) bitmap.recycle()
        }
    }
}

/** PNG is lossless; the value is ignored. */
private const val PNG_QUALITY = 100
