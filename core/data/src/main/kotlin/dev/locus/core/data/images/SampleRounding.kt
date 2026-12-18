package dev.locus.core.data.images

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
import kotlin.math.roundToInt

/** Which way [sampleSize] rounds when no power of two lands exactly on the wanted edge. */
enum class SampleRounding {
    /**
     * The decoded long edge stays at least the wanted one: for a picture scaled down afterwards to
     * exactly that size (an attached photo, view_image) or fitted whole into a box that size.
     */
    KEEP_DETAIL,

    /** The decoded long edge is at most the wanted one: a hard cap on memory (the full-screen viewers). */
    WITHIN,

    /**
     * The decoded short edge stays at least the wanted one: for a picture cropped to fill a square
     * that size (a thumbnail), where the short edge is the one drawn edge to edge.
     */
    COVER,
}

/** A box in pixels that a picture is drawn into, cropped to fill it ([decodeCovering]). */
data class PixelBox(val width: Int, val height: Int)

/**
 * The power-of-two `inSampleSize` for a [width] × [height] picture wanted at [maxEdge] px, rounded as
 * [rounding] says; 1 for a picture already small enough or an unknown size (0 or less).
 */
fun sampleSize(width: Int, height: Int, maxEdge: Int, rounding: SampleRounding = SampleRounding.WITHIN): Int {
    if (rounding == SampleRounding.COVER) return coverSampleSize(width, height, maxEdge, maxEdge)
    val edge = maxOf(width, height)
    var sample = 1
    if (edge > 0 && maxEdge > 0) {
        when (rounding) {
            SampleRounding.KEEP_DETAIL -> while (edge / (sample * 2) >= maxEdge) sample *= 2
            else -> while (edge / sample > maxEdge) sample *= 2
        }
    }
    return sample
}

/**
 * The largest power-of-two `inSampleSize` that still leaves a [width] × [height] picture at least
 * [boxWidth] × [boxHeight], so it fills that box when cropped; 1 when it's smaller or its size unknown.
 */
fun coverSampleSize(width: Int, height: Int, boxWidth: Int, boxHeight: Int): Int {
    if (minOf(width, height) <= 0 || minOf(boxWidth, boxHeight) <= 0) return 1
    var sample = 1
    while (width / (sample * 2) >= boxWidth && height / (sample * 2) >= boxHeight) sample *= 2
    return sample
}

/**
 * Decodes a picture already subsampled toward [maxEdge] ([sampleSize]): [decode] runs once for the
 * size only, then once for the pixels, so a huge file never has to fit in memory at full size. When
 * its size can't be read, it's decoded at [fallbackSample] if there is one (as the callers that had
 * no size check did), else null; null too when it can't be decoded.
 */
fun decodeSampled(
    maxEdge: Int,
    rounding: SampleRounding = SampleRounding.WITHIN,
    fallbackSample: Int? = null,
    decode: (BitmapFactory.Options) -> Bitmap?,
): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    decode(bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return fallbackSample?.let { s -> decode(BitmapFactory.Options().apply { inSampleSize = s }) }
    return decode(BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxEdge, rounding) })
}

/** [decodeSampled] for the file at [path]. */
fun decodeSampled(path: String, maxEdge: Int, rounding: SampleRounding = SampleRounding.WITHIN, fallbackSample: Int? = null): Bitmap? =
    decodeSampled(maxEdge, rounding, fallbackSample) { BitmapFactory.decodeFile(path, it) }

/**
 * Decodes a picture for the [box] it's drawn in, cropped to fill it (given the picture's own size, as
 * a grid tile's shape depends on it): subsampled by [coverSampleSize], then scaled down in the same
 * decode to just cover the box, so it's neither upscaled where it's drawn nor kept larger than that.
 * [fallbackSample] and null as for [decodeSampled].
 */
fun decodeCovering(fallbackSample: Int? = null, box: (Int, Int) -> PixelBox, decode: (BitmapFactory.Options) -> Bitmap?): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    decode(bounds)
    val w = bounds.outWidth
    val h = bounds.outHeight
    if (w <= 0 || h <= 0) return fallbackSample?.let { s -> decode(BitmapFactory.Options().apply { inSampleSize = s }) }
    val target = box(w, h)
    val sample = coverSampleSize(w, h, target.width, target.height)
    return decode(coverOptions(w / sample, h / sample, target).apply { inSampleSize = sample })
}

/**
 * [decodeCovering] for the file at [path]. A picture of another shape than its box is cropped to the
 * box's centre, as ContentScale.Crop draws it, so only that part is decoded ([region]), which keeps a
 * long page capture in a short tile small; when [region] can't read the file (a GIF), or fails, the
 * whole picture is decoded as for any other.
 */
fun decodeCovering(
    path: String,
    fallbackSample: Int? = null,
    region: (String) -> BitmapRegionDecoder? = ::openRegion,
    box: (Int, Int) -> PixelBox,
): Bitmap? {
    val whole: (BitmapFactory.Options) -> Bitmap? = { BitmapFactory.decodeFile(path, it) }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { whole(it) }
    val target = if (bounds.outWidth > 0 && bounds.outHeight > 0) box(bounds.outWidth, bounds.outHeight) else null
    val crop = target?.let { centreCrop(bounds.outWidth, bounds.outHeight, it) }
    return crop?.let { decodeRegion(path, it, target, region) } ?: decodeCovering(fallbackSample, { _, _ -> target ?: PixelBox(0, 0) }, whole)
}

/**
 * The centre of a [width] × [height] picture in [box]'s shape, rounded up, so it still covers the box;
 * null when that's the whole picture (or there's no box), as there'd be nothing to leave out.
 */
private fun centreCrop(width: Int, height: Int, box: PixelBox): Rect? {
    if (minOf(box.width, box.height) <= 0) return null
    fun ceilDiv(a: Long, b: Long): Int = ((a + b - 1) / b).toInt()
    val wider = width.toLong() * box.height > height.toLong() * box.width
    val w = if (wider) ceilDiv(height.toLong() * box.width, box.height.toLong()).coerceAtMost(width) else width
    val h = if (wider) height else ceilDiv(width.toLong() * box.height, box.width.toLong()).coerceAtMost(height)
    val left = (width - w) / 2
    val top = (height - h) / 2
    return Rect(left, top, left + w, top + h).takeIf { w < width || h < height }
}

/**
 * [crop] of the picture at [path] at the sample that still covers [box], then scaled down to just cover
 * it (the region decoder doesn't scale); null when [open] can't read it or the decode fails.
 */
private fun decodeRegion(path: String, crop: Rect, box: PixelBox, open: (String) -> BitmapRegionDecoder?): Bitmap? = runCatching {
    val decoder = open(path) ?: return@runCatching null
    try {
        val sample = coverSampleSize(crop.width(), crop.height(), box.width, box.height)
        decoder.decodeRegion(crop, BitmapFactory.Options().apply { inSampleSize = sample })?.let { scaledToCover(it, box) }
    } finally {
        decoder.recycle()
    }
}.getOrNull()

/** [bitmap] scaled down until one edge is the box's and the other at least its; itself when it's no bigger (the old one is recycled otherwise). */
private fun scaledToCover(bitmap: Bitmap, box: PixelBox): Bitmap {
    val factor = maxOf(box.width.toFloat() / bitmap.width, box.height.toFloat() / bitmap.height)
    if (factor >= 1f) return bitmap
    val w = (bitmap.width * factor).roundToInt().coerceAtLeast(box.width)
    val h = (bitmap.height * factor).roundToInt().coerceAtLeast(box.height)
    val out = Bitmap.createScaledBitmap(bitmap, w, h, true)
    if (out !== bitmap) bitmap.recycle()
    return out
}

/** A region decoder for the file at [path]; null for a format it can't read (GIF) or an unreadable file. */
fun openRegion(path: String): BitmapRegionDecoder? = runCatching {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        BitmapRegionDecoder.newInstance(path)
    } else {
        @Suppress("DEPRECATION")
        BitmapRegionDecoder.newInstance(path, false)
    }
}.getOrNull()

/**
 * Options that scale a [width] × [height] (already subsampled) decode down to just cover [box], by the
 * edge that needs the larger share of it; none when it's no bigger than the box. The decoder scales by
 * inTargetDensity / inDensity, so the edge that binds comes out exactly the box's, the other at least.
 */
private fun coverOptions(width: Int, height: Int, box: PixelBox): BitmapFactory.Options = BitmapFactory.Options().apply {
    // Nothing to scale when it's no bigger than the box on either edge (or there's no box).
    if (minOf(box.width, box.height) <= 0 || width <= box.width || height <= box.height) return@apply
    val widthBinds = box.width.toLong() * height >= box.height.toLong() * width
    inScaled = true
    inDensity = if (widthBinds) width else height
    inTargetDensity = if (widthBinds) box.width else box.height
}
