package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.mcp.McpPictures
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.model.NotShownReason
import dev.locus.core.model.Part
import dev.locus.core.model.ToolExtra
import dev.locus.core.model.ViewImages

/**
 * The pictures of a tool step, under its label: the ones the model saw ([Part.ToolResult.images], view_image's and
 * an MCP server's), then the ones only the user sees ([ToolExtra.Picture], from a server, when the chat's model can't
 * see images) with a line saying so, then a line per reason for pictures Locus didn't show. Nothing for a result
 * without any (docs/design/mcp-connectors.md, "Pictures in replies").
 */
@Composable
internal fun ToolResultPictures(result: Part.ToolResult, modifier: Modifier = Modifier) {
    val onlyYou = result.extras.filterIsInstance<ToolExtra.Picture>().map { it.image }
    if (result.images.isEmpty() && onlyYou.isEmpty() && result.extras.none { it is ToolExtra.PictureNotShown }) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        ToolImages(result.images)
        if (onlyYou.isNotEmpty()) {
            ToolImages(onlyYou)
            // One or several, not a count: Portuguese's "one" covers 0 too, and the count is shown by the grid.
            SupportingText(stringResource(if (onlyYou.size == 1) R.string.chat_tool_picture_only_you else R.string.chat_tool_pictures_only_you))
        }
        PicturesNotShown(result.extras, tooMany = ViewImages.MAX_IMAGES)
    }
}

/** A line per reason for the pictures among [extras] that Locus didn't show; [tooMany] is the most it shows here. */
// Lines straight into the caller's column.
@Suppress("MultipleEmitters")
@Composable
internal fun PicturesNotShown(extras: List<ToolExtra>, tooMany: Int) {
    val counts = extras.filterIsInstance<ToolExtra.PictureNotShown>().groupingBy { it.reason }.eachCount()
    // In one order whatever the server's, so the same result always reads the same.
    NotShownReason.entries.forEach { reason -> counts[reason]?.let { count -> SupportingText(notShownLine(reason, count, tooMany)) } }
}

@Composable
private fun notShownLine(reason: NotShownReason, count: Int, tooMany: Int): String = when (reason) {
    NotShownReason.TOO_LARGE -> pluralStringResource(
        R.plurals.chat_tool_pictures_too_large, count, count, McpPictures.MAX_PICTURE_BYTES / BYTES_PER_MB, (McpPictures.MAX_PIXELS / PIXELS_PER_MILLION).toInt(),
    )
    NotShownReason.BROKEN -> pluralStringResource(R.plurals.chat_tool_pictures_broken, count, count)
    NotShownReason.UNSUPPORTED -> pluralStringResource(R.plurals.chat_tool_pictures_unsupported, count, count)
    NotShownReason.TOO_MANY -> pluralStringResource(R.plurals.chat_tool_pictures_too_many, count, count, tooMany)
    NotShownReason.ADDRESS_ONLY -> pluralStringResource(R.plurals.chat_reply_pictures_address_only, count, count)
    NotShownReason.STORAGE_FULL -> pluralStringResource(R.plurals.chat_tool_pictures_storage_full, count, count)
    NotShownReason.CHAT_FULL -> pluralStringResource(R.plurals.chat_tool_pictures_chat_full, count, count)
}

private const val BYTES_PER_MB = 1024 * 1024
private const val PIXELS_PER_MILLION = 1_000_000L
