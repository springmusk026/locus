package dev.locus.core.markdown

import android.graphics.Paint
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.compose.extendedspans.ExtendedSpanPainter
import com.mikepenz.markdown.compose.extendedspans.ExtendedSpans
import com.mikepenz.markdown.compose.extendedspans.SpanDrawInstructions
import com.mikepenz.markdown.model.MarkdownExtendedSpans
import com.mikepenz.markdown.model.markdownExtendedSpans
import dev.locus.core.designsystem.CodeFont
import dev.locus.core.designsystem.InlineCodeChip

/**
 * Inline code as [InlineCodeChip]s: pass to `Markdown(extendedSpans = …)` with
 * `typography.inlineCode = InlineCodeChip.style` and `colors.inlineCodeBackground = InlineCodeChip.fill`.
 */
@Composable
fun inlineCodeChips(): MarkdownExtendedSpans {
    val density = LocalDensity.current
    return markdownExtendedSpans {
        remember(density) {
            with(density) { ExtendedSpans(InlineCodeChipPainter(InlineCodeChip.padH.toPx(), InlineCodeChip.padV.toPx(), InlineCodeChip.radius.toPx())) }
        }
    }
}

/**
 * Draws a span's background (the renderer gives inline code one) as a rounded box around its glyphs: from
 * the code font's ascent to its descent on the line's baseline, plus [padV], and [padH] beyond the run's ends.
 * The renderer's own background fills the whole line height, so a paragraph of spans became grey bars.
 * A span that wraps gets one box per line.
 */
internal class InlineCodeChipPainter(private val padH: Float, private val padV: Float, private val radius: Float) : ExtendedSpanPainter() {

    override fun decorate(span: SpanStyle, start: Int, end: Int, text: AnnotatedString, builder: AnnotatedString.Builder): SpanStyle {
        if (span.background == Color.Unspecified || span.background == Color.Transparent) return span
        // The colour and the code's size travel with the text, for drawInstructionsFor to read after layout.
        builder.addStringAnnotation(TAG, encode(span.background, span.fontSize), start, end)
        // The renderer pads inline code with a space at each end, its stand-in for a chip's padding: beside a
        // real chip that read as a word gap ("`foo` , so"). Those spaces shrink to [InlineCodeChip.edgeSpace], which just
        // clears the chip. The returned style is added after these, so it gives up its size to them.
        val lead = end > start && text.text[start].isWhitespace()
        val trail = end - 1 > start && text.text[end - 1].isWhitespace()
        val innerStart = if (lead) start + 1 else start
        val innerEnd = if (trail) end - 1 else end
        if (lead) builder.addStyle(SpanStyle(fontSize = InlineCodeChip.edgeSpace), start, innerStart)
        if (trail) builder.addStyle(SpanStyle(fontSize = InlineCodeChip.edgeSpace), innerEnd, end)
        if (innerEnd > innerStart) builder.addStyle(SpanStyle(fontSize = span.fontSize), innerStart, innerEnd)
        return span.copy(background = Color.Unspecified, fontSize = TextUnit.Unspecified)
    }

    override fun decorate(linkAnnotation: LinkAnnotation, start: Int, end: Int, text: AnnotatedString, builder: AnnotatedString.Builder): LinkAnnotation = linkAnnotation

    override fun drawInstructionsFor(layoutResult: TextLayoutResult, color: Color?): SpanDrawInstructions {
        val text = layoutResult.layoutInput.text
        val density = layoutResult.layoutInput.density
        val base = layoutResult.layoutInput.style.fontSize
        val chips = text.getStringAnnotations(TAG, 0, text.length).flatMap { range ->
            val (fill, size) = decode(range.item)
            val metrics = monoMetrics(fontPx(size, base, density))
            chipBoxes(layoutResult, range.start, range.end).map { (line, left, right) ->
                val baseline = layoutResult.getLineBaseline(line)
                fill to chipRect(left, right, baseline, metrics.first, metrics.second, padH, padV)
            }
        }
        return object : SpanDrawInstructions {
            override fun DrawScope.draw() {
                chips.forEach { (fill, rect) -> drawRoundRect(fill, Offset(rect.left, rect.top), Size(rect.width, rect.height), CornerRadius(radius)) }
            }
        }
    }

    /**
     * Each line the run [start] until [end] covers, with the left and right edge of its visible glyphs there.
     * Spaces at either end of a line's part are left out (one hangs at a line break, and the run may carry them).
     */
    private fun chipBoxes(layout: TextLayoutResult, start: Int, end: Int): List<Triple<Int, Float, Float>> {
        if (end <= start) return emptyList()
        val text = layout.layoutInput.text.text
        val first = layout.getLineForOffset(start)
        val last = layout.getLineForOffset(end - 1)
        return (first..last).mapNotNull { line ->
            var from = maxOf(start, layout.getLineStart(line))
            var to = minOf(end, layout.getLineEnd(line))
            while (from < to && text[from].isWhitespace()) from++
            while (to > from && text[to - 1].isWhitespace()) to--
            if (to <= from) return@mapNotNull null
            // Character boxes, not caret positions: the caret at a line's end is the next line's start.
            val a = layout.getBoundingBox(from)
            val b = layout.getBoundingBox(to - 1)
            Triple(line, minOf(a.left, b.left), maxOf(a.right, b.right))
        }
    }

    private fun encode(fill: Color, size: TextUnit): String = when {
        size.isSp -> "${fill.value}|sp|${size.value}"
        size.isEm -> "${fill.value}|em|${size.value}"
        else -> "${fill.value}||"
    }

    private fun decode(item: String): Pair<Color, TextUnit> {
        val (fill, unit, value) = item.split('|')
        val size = when (unit) {
            "sp" -> value.toFloat().sp
            "em" -> value.toFloat().em
            else -> TextUnit.Unspecified
        }
        return Color(fill.toULong()) to size
    }

    /** The code's size in pixels: its own (sp, or em of the paragraph's), else the paragraph's. */
    private fun fontPx(size: TextUnit, base: TextUnit, density: Density): Float = with(density) {
        val basePx = if (base.isSpecified) base.toPx() else DEFAULT_SP * this.fontScale * this.density
        when {
            size.isSp -> size.toPx()
            size.isEm -> basePx * size.value
            else -> basePx
        }
    }

    /** The monospace font's ascent (negative, above the baseline) and descent at [px]. */
    private fun monoMetrics(px: Float): Pair<Float, Float> {
        val paint = Paint().apply {
            typeface = CodeFont.typeface
            textSize = px
        }
        return paint.fontMetrics.let { it.ascent to it.descent }
    }

    private companion object {
        const val TAG = "locus-inline-code"
        const val DEFAULT_SP = 16f
    }
}

/**
 * The chip around a run from [left] to [right] on a line with [baseline]: the code font's [ascent] (negative)
 * to [descent] around the baseline, widened by [padH] and [padV]. Pure, so the geometry is unit-tested.
 */
internal fun chipRect(left: Float, right: Float, baseline: Float, ascent: Float, descent: Float, padH: Float, padV: Float): Rect =
    Rect(left - padH, baseline + ascent - padV, right + padH, baseline + descent + padV)
