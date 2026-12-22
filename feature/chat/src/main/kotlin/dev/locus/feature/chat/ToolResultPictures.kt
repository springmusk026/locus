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
    val notShown = result.extras.filterIsInstance<ToolExtra.PictureNotShown>().groupingBy { it.reason }.eachCount()
    if (result.images.isEmpty() && onlyYou.isEmpty() && notShown.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        ToolImages(result.images)
        if (onlyYou.isNotEmpty()) {
            ToolImages(onlyYou)
            // One or several, not a count: Portuguese's "one" covers 0 too, and the count is shown by the grid.
            SupportingText(stringResource(if (onlyYou.size == 1) R.string.chat_tool_picture_only_you else R.string.chat_tool_pictures_only_you))
        }
        // In one order whatever the server's, so the same result always reads the same.
        NotShownReason.entries.forEach { reason -> notShown[reason]?.let { count -> SupportingText(notShownLine(reason, count)) } }
    }
}

@Composable
private fun notShownLine(reason: NotShownReason, count: Int): String = when (reason) {
    NotShownReason.TOO_LARGE -> pluralStringResource(
        R.plurals.chat_tool_pictures_too_large, count, count, McpPictures.MAX_PICTURE_BYTES / BYTES_PER_MB, (McpPictures.MAX_PIXELS / PIXELS_PER_MILLION).toInt(),
    )
    NotShownReason.BROKEN -> pluralStringResource(R.plurals.chat_tool_pictures_broken, count, count)
    NotShownReason.UNSUPPORTED -> pluralStringResource(R.plurals.chat_tool_pictures_unsupported, count, count)
    NotShownReason.TOO_MANY -> pluralStringResource(R.plurals.chat_tool_pictures_too_many, count, count, ViewImages.MAX_IMAGES)
    NotShownReason.STORAGE_FULL -> pluralStringResource(R.plurals.chat_tool_pictures_storage_full, count, count)
}

private const val BYTES_PER_MB = 1024 * 1024
private const val PIXELS_PER_MILLION = 1_000_000L
