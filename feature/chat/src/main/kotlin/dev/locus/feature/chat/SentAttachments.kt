package dev.locus.feature.chat

import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import dev.locus.core.data.images.PixelBox
import dev.locus.core.data.images.SampleRounding
import dev.locus.core.data.images.decodeCovering
import dev.locus.core.data.images.decodeSampled
import dev.locus.core.designsystem.FileChip
import dev.locus.core.designsystem.GridImage
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.ImageGallery
import dev.locus.core.designsystem.ImageGrid
import dev.locus.core.designsystem.ImageGridCompactSize
import dev.locus.core.designsystem.ImageGridSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.durationLabel
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.imageGridTilePx
import dev.locus.core.designsystem.asString
import dev.locus.core.model.Part
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * What the user sent with a message, above its bubble at the end of the row: the pictures as one
 * compact [ImageGrid] (a tap opens them full screen, swipeable), then any other files as [FileChip]s.
 */
@Composable
internal fun SentAttachments(attachments: List<Part.Attachment>, modifier: Modifier = Modifier) {
    if (attachments.isEmpty()) return
    val images = attachments.filter { it.isImage() }
    val files = attachments.filterNot { it.isImage() }
    val context = LocalContext.current
    val resources = LocalResources.current
    var open by rememberSaveable { mutableStateOf<Int?>(null) }
    Column(modifier, horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        if (images.isNotEmpty()) {
            val grid = images.mapIndexed { i, a ->
                key(a.path) {
                    val thumb = rememberAttachmentThumbnail(a, images.size, i, ImageGridSize)
                    GridImage(thumb.bitmap, missing = thumb.missing, label = photoLabel(i, images.size, a.name).asString())
                }
            }
            ImageGrid(grid, onOpen = { open = it })
        }
        if (files.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xs, Alignment.End), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                files.forEach { FileChip(it.name, listOfNotNull(it.audio?.durationMs?.let { ms -> durationLabel(resources, ms) }, Formatter.formatShortFileSize(context, it.sizeBytes)).joinToString(" · ")) }
            }
        }
    }
    open?.let { start ->
        ImageGallery(images.size, start, label = { photoLabel(it, images.size, images[it].name).asString(resources) }, onDismiss = { open = null }) { i ->
            FullImage(images[i])
        }
    }
}

/**
 * The images a tool showed the model (view_image), small inside its step row: Locus's own copies, so
 * they show what the model saw even if the workspace file changed since. A tap opens them full screen.
 * A reply's own pictures use it too, at the [size] of the user's ([ReplyPicturesView]).
 */
@Composable
internal fun ToolImages(images: List<Part.Attachment>, modifier: Modifier = Modifier, size: Dp = ImageGridCompactSize) {
    if (images.isEmpty()) return
    val resources = LocalResources.current
    var open by rememberSaveable { mutableStateOf<Int?>(null) }
    val grid = images.mapIndexed { i, a ->
        key(a.path) {
            val thumb = rememberAttachmentThumbnail(a, images.size, i, size)
            GridImage(thumb.bitmap, missing = thumb.missing, label = toolImageLabel(i, images.size, a).asString())
        }
    }
    ImageGrid(grid, onOpen = { open = it }, modifier = modifier, size = size)
    open?.let { start ->
        ImageGallery(images.size, start, label = { toolImageLabel(it, images.size, images[it]).asString(resources) }, onDismiss = { open = null }) { i ->
            FullImage(images[i])
        }
    }
}

/** "Image 1 of 2, chart.png, 1568×980": what TalkBack says for an image a tool looked at. */
internal fun toolImageLabel(index: Int, count: Int, a: Part.Attachment): UiText {
    val name = dev.locus.core.llm.toolImageLabel(a)
    return if (count == 1) UiText.Res(dev.locus.core.designsystem.R.string.designsystem_image_named, name)
    else UiText.Res(dev.locus.core.designsystem.R.string.designsystem_image_named_of, index + 1, count, name)
}

/** "Photo 1 of 2, IMG_1400.jpg": what TalkBack says for a picture in a message. */
internal fun photoLabel(index: Int, count: Int, name: String): UiText =
    if (count == 1) UiText.Res(R.string.chat_attachments_photo, name) else UiText.Res(R.string.chat_attachments_photo_of, index + 1, count, name)

private fun Part.Attachment.isImage() = mimeType.startsWith("image/")

/** A thumbnail being decoded: the bitmap once ready, and whether the file turned out to be missing or unreadable. */
internal class Thumbnail(val bitmap: ImageBitmap?, val missing: Boolean)

/**
 * [a]'s thumbnail as tile [index] of [count] in an [ImageGrid] [size] wide, decoded for that tile
 * ([decodeGridThumbnail]), and whether there's nothing to show (the file was removed), so the tile can say so.
 */
@Composable
internal fun rememberAttachmentThumbnail(a: Part.Attachment, count: Int, index: Int, size: Dp): Thumbnail {
    val density = LocalDensity.current
    val sizePx = with(density) { size.roundToPx() }
    val gapPx = with(density) { Spacing.xxs.roundToPx() }
    if (LocalInspectionMode.current) {
        return remember(a.path, count, index, sizePx) { decodeGridThumbnail(a, count, index, sizePx, gapPx).let { Thumbnail(it, missing = it == null) } }
    }
    val state by produceState<Thumbnail>(Thumbnail(null, missing = false), a.path, count, index, sizePx) {
        val bitmap = withContext(Dispatchers.IO) { decodeGridThumbnail(a, count, index, sizePx, gapPx) }
        value = Thumbnail(bitmap, missing = bitmap == null)
    }
    return state
}

/**
 * [a]'s picture for the tile [imageGridTilePx] gives it, cropped to fill it: both edges at least the
 * tile's (never upscaled where it's drawn) and no larger. One of another shape than its tile (a long page
 * capture alone, a wide photo in a square) has only the centre the tile shows decoded. One whose size can't be read is decoded at a
 * quarter, as before. Null for other files and ones that can't be decoded.
 */
internal fun decodeGridThumbnail(a: Part.Attachment, count: Int, index: Int, sizePx: Int, gapPx: Int): ImageBitmap? {
    if (!a.mimeType.startsWith("image/")) return null
    return runCatching {
        decodeCovering(a.path, fallbackSample = UNKNOWN_SIZE_SAMPLE) { w, h ->
            imageGridTilePx(count, index, w, h, sizePx, gapPx).let { PixelBox(it.width, it.height) }
        }?.asImageBitmap()
    }.getOrNull()
}

/** A picture full screen, decoded at up to [FULL_EDGE] px on its long edge. */
@Composable
internal fun FullImage(a: Part.Attachment) {
    val decoded by produceState<Thumbnail>(Thumbnail(null, missing = false), a.path) {
        val bitmap = withContext(Dispatchers.IO) { decodeFull(a.path) }
        value = Thumbnail(bitmap, missing = bitmap == null)
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val bitmap = decoded.bitmap
        when {
            bitmap != null -> Image(bitmap, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            decoded.missing -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Icon(LocusIcons.Image, contentDescription = null, modifier = Modifier.size(IconSize.large))
                SupportingText(stringResource(R.string.chat_attachments_missing))
            }
            else -> InlineSpinner()
        }
    }
}

private const val FULL_EDGE = 2048

private fun decodeFull(path: String): ImageBitmap? = runCatching {
    decodeSampled(path, FULL_EDGE, SampleRounding.WITHIN)?.asImageBitmap()
}.getOrNull()
