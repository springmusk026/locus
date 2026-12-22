package dev.locus.feature.chat

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import dev.locus.core.agent.tools.SendFile
import dev.locus.core.data.mcp.McpFiles
import dev.locus.core.data.mcp.McpLinks
import dev.locus.core.designsystem.ChatSizes
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.model.FileRefusal
import dev.locus.core.model.FileTrees
import dev.locus.core.model.HiddenText
import dev.locus.core.model.Part
import dev.locus.core.model.ToolExtra
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The files and links of an MCP tool step, under its pictures (docs/design/mcp-connectors.md, "Files and links in
 * replies"): the saved files as a reply's file list ([ChatFilesGroup]: Open, Open with another app, Share, Save,
 * Copy path; one deleted since shows as gone), a line per reason for files not saved, then the links, each opened
 * only through the link check as outside content, and a line for links past the most shown. Nothing opens by itself.
 */
@Composable
internal fun ToolResultFiles(result: Part.ToolResult, modifier: Modifier = Modifier) {
    val files = result.extras.filterIsInstance<ToolExtra.File>()
    val links = result.extras.filterIsInstance<ToolExtra.Link>()
    val notSaved = result.extras.filterIsInstance<ToolExtra.FileNotSaved>().groupingBy { it.reason }.eachCount()
    val linksOver = result.extras.filterIsInstance<ToolExtra.LinksNotShown>().sumOf { it.count }
    // Nothing of this kind: pictures alone, or text.
    if (result.extras.none { it !is ToolExtra.Picture && it !is ToolExtra.PictureNotShown }) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        if (files.isNotEmpty()) ChatFilesGroup(rememberConnectorFiles(files), groupKey = "mcp-files:${result.callId}")
        // In one order whatever the server's, so the same result always reads the same.
        FileRefusal.entries.forEach { reason -> notSaved[reason]?.let { SupportingText(notSavedLine(reason, it)) } }
        if (links.isNotEmpty()) ConnectorLinks(links)
        if (linksOver > 0) SupportingText(pluralStringResource(R.plurals.chat_tool_links_not_shown, linksOver, linksOver, McpFiles.MAX_LINKS))
    }
}

/** [files] as file rows: ready while the file is still there (checked off the main thread, links not followed), gone otherwise. */
@Composable
private fun rememberConnectorFiles(files: List<ToolExtra.File>): List<ChatFile> {
    val still = LocalInspectionMode.current
    val present by produceState(if (still) files.map(::present) else null, files) {
        if (!still) value = withContext(Dispatchers.IO) { files.map(::present) }
    }
    return files.mapIndexed { i, f -> connectorFile(f, present?.getOrNull(i)) }
}

private fun present(f: ToolExtra.File): Boolean = File(f.path).let { it.isFile && !FileTrees.isLink(it) }

/** One saved file as a row: its type (from its bytes) where a reply's file shows its folder; null [present] while it's being checked. */
internal fun connectorFile(f: ToolExtra.File, present: Boolean?): ChatFile {
    val name = HiddenText.strip(f.name)
    val info = SentFileInfo(name, f.size, f.path, f.mimeType, f.storedPath)
    val status = when (present) {
        null -> ChatFile.Status.LOOKING
        true -> ChatFile.Status.READY
        false -> ChatFile.Status.GONE
    }
    return ChatFile(key = "mcp:${f.storedPath}", name = name, path = f.storedPath, status = status, info = info.takeIf { present == true }, note = HiddenText.strip(f.type))
}

/**
 * The links, in a card like the file list: a web link (http, https) is a row that opens through [GuardedLinks] as
 * text written after outside content, so a host the user didn't name asks first; any other link is plain text.
 */
@Composable
private fun ConnectorLinks(links: List<ToolExtra.Link>) {
    val outside = LocalLinkContext.current.copy(outsideContent = true, openFile = null, openWebPage = null)
    CompositionLocalProvider(LocalLinkContext provides outside) {
        GuardedLinks {
            LocusCard(Modifier.fillMaxWidth().widthIn(max = ChatSizes.mediaCard), contentPadding = PaddingValues(0.dp)) {
                SupportingText(
                    stringResource(R.string.chat_tool_links_heading),
                    Modifier.padding(start = Spacing.md, end = Spacing.md, top = Spacing.sm),
                )
                links.forEachIndexed { i, link ->
                    // A web link's row has an icon; plain text lines up with the card's edge.
                    if (i > 0) GroupDivider(inset = if (McpLinks.hostOf(link.url) != null) Spacing.md + IconSize.tile + Spacing.md else Spacing.md)
                    LinkRow(link)
                }
            }
        }
    }
}

@Composable
private fun LinkRow(link: ToolExtra.Link) {
    val handler = LocalUriHandler.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val clipLabel = stringResource(R.string.chat_clip_link)
    val label = McpLinks.shown(link.label, LABEL_MAX).ifEmpty { McpLinks.shown(link.url, LABEL_MAX) }
    val shown = McpLinks.shown(link.url, URL_MAX)
    // Read again from the address, so a stored row can never make another scheme tappable; the link check sees
    // exactly the address that opens (lower-case scheme, the host's ASCII form).
    val url = McpLinks.opened(shown)
    val host = url?.let(McpLinks::hostOf)
    if (url == null || host == null) {
        val text = stringResource(R.string.chat_tool_link_not_web, label, shown)
        SupportingText(text, Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.sm).clearAndSetSemantics { contentDescription = text })
        return
    }
    // The host as it opens (`xn--` for a name in another script), so what's shown is what's checked.
    val facts = linkFacts(link, host)
    val copy = FileMenuItem(stringResource(R.string.chat_link_copy)) {
        scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(clipLabel, url))) }
    }
    FileListRow(
        name = label,
        subtitle = AnnotatedString(facts.joinToString(" · ")),
        label = stringResource(R.string.chat_tool_link_label, label, facts.joinToString(", ")),
        items = listOf(copy),
        onClick = { handler.openUri(url) },
        clickLabel = stringResource(R.string.chat_tool_link_open),
    ) {
        Icon(LocusIcons.Globe, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(IconSize.tile))
    }
}

/** The host (in the ASCII form it opens in), then the type and size the server gave, when it gave them. */
private fun linkFacts(link: ToolExtra.Link, host: String): List<String> =
    listOfNotNull(host, link.mimeType?.let { McpLinks.shown(it, TYPE_MAX) }?.ifEmpty { null }, link.size?.let(SendFile::readableSize))

@Composable
private fun notSavedLine(reason: FileRefusal, count: Int): String = when (reason) {
    FileRefusal.TOO_LARGE -> pluralStringResource(R.plurals.chat_tool_files_too_large, count, count, McpFiles.MAX_FILE_BYTES / BYTES_PER_MB)
    FileRefusal.BROKEN -> pluralStringResource(R.plurals.chat_tool_files_broken, count, count)
    FileRefusal.TOO_MANY -> pluralStringResource(R.plurals.chat_tool_files_too_many, count, count, McpFiles.MAX_FILES)
    FileRefusal.NO_ROOM -> pluralStringResource(R.plurals.chat_tool_files_no_room, count, count, (McpFiles.MAX_ROOM_BYTES / BYTES_PER_MB).toInt())
    FileRefusal.WRITE_FAILED -> pluralStringResource(R.plurals.chat_tool_files_write_failed, count, count)
    FileRefusal.READ_ONLY -> pluralStringResource(R.plurals.chat_tool_files_read_only, count, count)
    FileRefusal.SECRET -> pluralStringResource(R.plurals.chat_tool_files_secret, count, count)
}

private const val BYTES_PER_MB = 1024 * 1024
private const val LABEL_MAX = 200
private const val URL_MAX = 2_000
private const val TYPE_MAX = 100
