package dev.locus.core.designsystem

import androidx.compose.ui.unit.IntSize
import kotlin.math.ceil

/** The narrowest and widest shape [ImageGrid] gives a picture shown alone (width over height). */
internal const val MIN_RATIO = 0.6f
internal const val MAX_RATIO = 1.8f

/**
 * The size in pixels [ImageGrid] draws picture [index] of [count] at, for a grid [sizePx] wide with
 * [gapPx] between tiles, so its thumbnail can be decoded for that box: alone, the picture's own shape
 * ([imageWidth] × [imageHeight], a square when unknown) clamped as the grid clamps it; two or four and
 * more, half-width squares; three, one large tile and two small. Rounded up, so a decode that covers
 * it is never short by a pixel.
 */
fun imageGridTilePx(count: Int, index: Int, imageWidth: Int, imageHeight: Int, sizePx: Int, gapPx: Int): IntSize {
    val s = sizePx.toFloat()
    val inner = s - gapPx
    fun up(v: Float) = ceil(v - EPSILON).toInt()
    return when {
        count <= 1 -> {
            val ratio = if (imageWidth > 0 && imageHeight > 0) (imageWidth.toFloat() / imageHeight).coerceIn(MIN_RATIO, MAX_RATIO) else 1f
            if (ratio >= 1f) IntSize(sizePx, up(s / ratio)) else IntSize(up(s * ratio), sizePx)
        }
        // Three: a row two thirds of the size high, split 2 : 1; the small tiles share their column's height.
        count == THREE && index == 0 -> IntSize(up(inner * TWO_THIRDS), up(s * TWO_THIRDS))
        count == THREE -> IntSize(up(inner / THREE), up((s * TWO_THIRDS - gapPx) / 2))
        else -> up(inner / 2).let { IntSize(it, it) }
    }
}

private const val THREE = 3
private const val TWO_THIRDS = 2f / 3

/** Float division leaves 540 as 540.00006; that's still 540 px. */
private const val EPSILON = 0.001f
