package dev.locus.feature.workspace.preview

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LeftToRight
import dev.locus.core.designsystem.InLayout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import dev.locus.core.designsystem.CodeColors
import dev.locus.core.designsystem.CodeTextStyle
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.markdown.code.CodeLanguage
import dev.locus.core.markdown.code.CodeSpans
import dev.locus.core.markdown.code.codeStyles
import dev.locus.core.markdown.code.scanCode
import dev.locus.core.markdown.code.styled
import dev.locus.feature.workspace.R
import kotlinx.coroutines.withContext

/** Lines longer than this are cut for display (minified bundles would otherwise lay out one huge line). */
private const val MAX_LINE_CHARS = 2_000

/**
 * Above this the file shows plain. The viewer reads at most [FileLoader.MAX_TEXT_BYTES], so only a file that grows on the
 * way here (tabs, re-indented JSON) can pass it. Scanning 1,500,000 characters takes about 0.01 to 0.02 s on a desktop JVM.
 */
private const val MAX_HIGHLIGHT_CHARS = 2_000_000

/**
 * The text with its tabs expanded, and where the shown part of each line starts and ends. An overlong line is cut only
 * where it's shown: its colours come from the whole text, where a string that starts in it still has its end.
 */
private class CodeModel(val text: String, val lineStarts: IntArray, val lineEnds: IntArray, val widestColumns: Int, val cutLines: Int) {
    val lineCount get() = lineStarts.size

    private fun isCut(line: Int) = lineEnds[line] < text.length && text[lineEnds[line]] != '\n'

    fun line(i: Int, spans: CodeSpans?, styles: List<SpanStyle>): AnnotatedString {
        val shown = spans?.styled(text, lineStarts[i], lineEnds[i], styles) ?: AnnotatedString(text.substring(lineStarts[i], lineEnds[i]))
        return if (isCut(i)) shown + AnnotatedString(CUT_MARK) else shown
    }
}

private const val CUT_MARK = " …"

private fun prepare(source: String): CodeModel {
    val out = StringBuilder(source.length + 64)
    val starts = ArrayList<Int>()
    val ends = ArrayList<Int>()
    var widest = 0
    var cut = 0
    source.removePrefix("\uFEFF").lineSequence().forEach { raw ->
        val line = raw.removeSuffix("\r").replace("\t", "    ")
        val shown = minOf(line.length, MAX_LINE_CHARS)
        if (shown < line.length) cut++
        if (starts.isNotEmpty()) out.append('\n')
        starts += out.length
        out.append(line)
        ends += starts.last() + shown
        // Wide (CJK, emoji) characters take about two monospace cells.
        var columns = if (shown < line.length) CUT_MARK.length else 0
        for (i in 0 until shown) columns += if (line[i].code >= 0x2E80) 2 else 1
        if (columns > widest) widest = columns
    }
    // A trailing newline is not an extra empty line worth numbering.
    if (starts.size > 1 && starts.last() == ends.last() && source.endsWith("\n")) {
        starts.removeAt(starts.lastIndex); ends.removeAt(ends.lastIndex)
        out.setLength(out.length - 1)
    }
    return CodeModel(out.toString(), starts.toIntArray(), ends.toIntArray(), widest, cut)
}

/**
 * A read-only code view: line-number gutter that stays put, monospace lines that scroll sideways
 * together, and the chat's code colours ([scanCode]). Lines are lazy, and each takes its colours from the scan when it's
 * shown, so large files stay smooth; the scan runs off the main thread and its colours swap in when ready.
 */
@Composable
internal fun CodeViewer(text: String, syntax: CodeLanguage?, modifier: Modifier = Modifier, notices: List<String> = emptyList()) {
    val markLine = LocalCodeLine.current
    val work = LocalPreviewDispatchers.current
    val model by produceState<CodeModel?>(null, text) { value = withContext(work.compute) { prepare(text) } }
    val m = model
    if (m == null) {
        LoadingState(modifier)
        return
    }
    val isDark = Locus.isDark
    // Kept with the text it was made from: right after another file is opened, the old one's colours may still be here.
    val scanned by produceState<Pair<CodeModel, CodeSpans>?>(null, m, syntax) {
        value = if (syntax == null || m.text.length > MAX_HIGHLIGHT_CHARS) null else withContext(work.compute) { m to scanCode(m.text, syntax) }
    }
    val spans = scanned?.takeIf { it.first === m }?.second
    val styles = remember(isDark) { codeStyles(CodeColors.of(isDark)) }

    val style = CodeTextStyle
    val measurer = rememberTextMeasurer()
    val charWidth = remember(style) { measurer.measure(AnnotatedString("M".repeat(64)), style).size.width / 64f }
    val density = LocalDensity.current
    val gutterDigits = m.lineCount.toString().length.coerceAtLeast(2)
    val gutterWidth = with(density) { (charWidth * gutterDigits).toDp() } + Spacing.md * 2
    val contentPad = with(density) { Spacing.md.toPx() }

    var viewport by remember { mutableIntStateOf(0) }
    var hOffset by remember(m) { mutableFloatStateOf(0f) }
    val maxOffset = (m.widestColumns * charWidth + contentPad * 2 - viewport).coerceAtLeast(0f)
    val hState = rememberScrollableState { delta ->
        val old = hOffset
        hOffset = (hOffset - delta).coerceIn(0f, maxOffset)
        old - hOffset
    }

    val allNotices = buildList {
        addAll(notices)
        if (m.cutLines > 0) add(pluralStringResource(R.plurals.workspace_preview_code_lines_cut, m.cutLines, m.cutLines, "%,d".format(MAX_LINE_CHARS)))
        if (syntax != null && m.text.length > MAX_HIGHLIGHT_CHARS) add(stringResource(R.string.workspace_preview_code_plain))
    }
    val codeColor = MaterialTheme.colorScheme.onSurface
    // onSurfaceVariant, not a faded onSurface: line numbers stay readable (4.5:1) on the gutter's tint.
    val gutterColor = MaterialTheme.colorScheme.onSurfaceVariant
    val gutterBg = MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill)

    val layout = LocalLayoutDirection.current
    val list = rememberLineScroll(m, markLine, itemsBefore = if (allNotices.isNotEmpty()) 1 else 0)
    val markColor = MaterialTheme.colorScheme.primary.copy(alpha = Emphasis.subtleFill)
    LeftToRight {
        LazyColumn(
            modifier
                .fillMaxSize()
                .onSizeChanged { viewport = it.width - with(density) { gutterWidth.roundToPx() } }
                .scrollable(hState, Orientation.Horizontal),
            state = list,
            contentPadding = PaddingValues(bottom = Spacing.xxl),
        ) {
            if (allNotices.isNotEmpty()) item(key = "notice") { InLayout(layout) { PreviewNote(allNotices) } }
            items(m.lineCount, key = { it }) { i ->
                val line = remember(m, spans, styles) { m.line(i, spans, styles) }
                Row(Modifier.fillMaxWidth().marked(markLine == i + 1, markColor)) {
                    Text(
                        (i + 1).toString(),
                        style = style,
                        color = gutterColor,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        modifier = Modifier.width(gutterWidth).background(gutterBg).padding(horizontal = Spacing.md),
                    )
                    Box(Modifier.weight(1f).clipToBounds()) {
                        Text(
                            line,
                            style = style,
                            color = codeColor,
                            softWrap = false,
                            maxLines = 1,
                            modifier = Modifier
                                .wrapContentWidth(Alignment.Start, unbounded = true)
                                .offset { IntOffset(-hOffset.toInt(), 0) }
                                .padding(horizontal = Spacing.md),
                        )
                    }
                }
            }
        }
    }
}

/** The line to scroll to and mark, when the viewer was opened at one ([dev.locus.feature.workspace.WorkspaceRoute]'s openLine). */
internal val LocalCodeLine = androidx.compose.runtime.staticCompositionLocalOf<Int?> { null }

/** The list's state, scrolled to [line] (a few lines of context above) once [m]'s lines are ready; [itemsBefore] items come before line 1. */
@Composable
private fun rememberLineScroll(m: CodeModel, line: Int?, itemsBefore: Int): androidx.compose.foundation.lazy.LazyListState {
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    androidx.compose.runtime.LaunchedEffect(m, line) {
        if (line != null) {
            val index = (line - 1).coerceIn(0, (m.lineCount - 1).coerceAtLeast(0)) + itemsBefore
            list.scrollToItem((index - LINE_CONTEXT).coerceAtLeast(0))
        }
    }
    return list
}

private fun Modifier.marked(on: Boolean, color: androidx.compose.ui.graphics.Color): Modifier = if (on) background(color) else this

/** Lines shown above a marked line, for context. */
private const val LINE_CONTEXT = 3

/** Above the content, what isn't shown and why: a cut file, plain colours, re-indented JSON. */
@Composable
internal fun PreviewNote(lines: List<String>, modifier: Modifier = Modifier) {
    Row(modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Icon(LocusIcons.Info, contentDescription = null, modifier = Modifier.size(IconSize.small), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        SupportingText(lines.joinToString("\n"))
    }
}
