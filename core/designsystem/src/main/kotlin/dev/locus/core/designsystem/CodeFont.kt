package dev.locus.core.designsystem

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import java.io.File
import kotlin.math.abs

/**
 * The one fixed-width font: code, paths, figures and the terminal. Use it, never `FontFamily.Monospace` or
 * `Typeface.MONOSPACE`: on a Samsung phone where the user picked a font of their own in the phone's settings, code was
 * seen in a proportional font, most likely because the phone puts that font in monospace's place too. So Android's own fixed-width font is read from its file, and
 * the system's `monospace` is what's left when there's no such file or it can't be used.
 *
 * On other phones nothing changes: this file is what `monospace` stands for in Android's font list
 * (frameworks/base `data/fonts/fonts.xml`). As with `monospace`,
 * - characters it lacks (Arabic, Chinese, emoji) come from the system's fonts: `Typeface.Builder` puts the default
 *   family's fallbacks behind the file (AOSP `Typeface.java`, `createFromFamiliesWithDefault` in 8.0, `CustomFallbackBuilder`
 *   in 14),
 * - bold is drawn from the regular weight. That is why [family] holds a `Font` and not the [typeface]: Compose
 *   doesn't embolden a `FontFamily(typeface)`, only a listed font (Compose's `FontSynthesis.android.kt`).
 */
object CodeFont {
    private val file = File("/system/fonts/DroidSansMono.ttf")

    /** For Compose. */
    val family: FontFamily by lazy { familyOf(file) }

    /** For a `Paint` or a `View`. */
    val typeface: Typeface by lazy { typefaceOf(file) ?: Typeface.MONOSPACE } // design-exception: what is left without the file

    internal fun familyOf(file: File): FontFamily {
        val own = if (typefaceOf(file) == null) null else runCatching { FontFamily(Font(file, variationSettings = FontVariation.Settings())) }.getOrNull()
        return own ?: FontFamily.Monospace // design-exception: what is left without the file
    }

    /** The font in [file], or null when it's missing, can't be read, isn't a font or isn't fixed-width. */
    internal fun typefaceOf(file: File): Typeface? =
        if (!file.canRead()) null else runCatching { Typeface.Builder(file).build() }.getOrNull()?.takeIf(::isFixedWidth)

    /** Also false for a damaged file whose letters all come from the fallback fonts. */
    private fun isFixedWidth(typeface: Typeface): Boolean {
        val paint = Paint().apply { this.typeface = typeface; textSize = MEASURED_AT }
        val wide = paint.measureText("W")
        return wide > 0 && abs(paint.measureText("i") - wide) < 1f
    }

    private const val MEASURED_AT = 100f
}
