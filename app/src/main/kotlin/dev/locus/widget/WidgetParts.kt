package dev.locus.widget

import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.TextUnit
import androidx.glance.ColorFilter
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ColumnScope
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.material3.ColorProviders
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import dev.locus.R
import dev.locus.core.designsystem.LocusDarkColors
import dev.locus.core.designsystem.LocusLightColors
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.WidgetFill
import dev.locus.core.designsystem.WidgetSizes

// What the three home-screen widgets share (docs/design/android-bridge.md, "The look"): Locus's palette, one surface that
// takes a state's colour only while the state is true, and its title with Locus's mark on the state's shape. Vectors and
// text only, no bitmaps.

/** Locus's own palette, light and dark. */
internal val WidgetPalette = ColorProviders(light = LocusLightColors, dark = LocusDarkColors)

/** What a widget's colours say: nothing, that something waits for the user, or that something is stopped at a limit. */
internal enum class WidgetState(val fill: WidgetFill?) { NEUTRAL(null), WAITING(WidgetFill.Waiting), STOPPED(WidgetFill.Stopped) }

private fun Pair<Color, Color>.provider(): ColorProvider = ColorProvider(day = first, night = second)

/** The colour of the words that name the state; the quiet text colour without one. */
@Composable
internal fun WidgetState.words(): ColorProvider = fill?.words?.provider() ?: GlanceTheme.colors.onSurfaceVariant

/** A widget's one surface, with the phone's own corner. */
@Composable
internal fun WidgetSurface(state: WidgetState, modifier: GlanceModifier = GlanceModifier, content: @Composable ColumnScope.() -> Unit) {
    val corner = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        GlanceModifier.cornerRadius(android.R.dimen.system_app_widget_background_radius)
    } else {
        GlanceModifier.cornerRadius(WidgetSizes.corner)
    }
    Column(
        modifier.fillMaxSize().appWidgetBackground().then(corner).background(state.fill?.fill?.provider() ?: GlanceTheme.colors.widgetBackground)
            .padding(horizontal = WidgetSizes.side, vertical = WidgetSizes.padding),
        content = content,
    )
}

/**
 * What the widget says first, bold, beside Locus's mark on the state's shape ([lit]: in Locus's colour while it works).
 * A [small] one has the mark's room too, rather than ending in "…".
 */
@Composable
internal fun WidgetTitle(text: String, state: WidgetState, maxLines: Int, small: Boolean, lit: Boolean = false) {
    val colors = GlanceTheme.colors
    Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (!small && LocalSize.current.width >= WidgetSizes.markWidth) {
            val strong = state.fill?.strong?.provider()
            val (shape, on) = when {
                strong != null -> strong to colors.background
                lit -> colors.primary to colors.onPrimary
                else -> colors.secondaryContainer to colors.onSecondaryContainer
            }
            Box(contentAlignment = Alignment.Center) {
                val image = if (strong != null) R.drawable.ic_widget_cookie else R.drawable.ic_widget_soft
                Image(ImageProvider(image), contentDescription = null, colorFilter = ColorFilter.tint(shape), modifier = GlanceModifier.size(WidgetSizes.mark))
                Image(ImageProvider(R.drawable.ic_widget_mark), contentDescription = null, colorFilter = ColorFilter.tint(on), modifier = GlanceModifier.size(WidgetSizes.mark))
            }
            Spacer(GlanceModifier.width(Spacing.sm))
        }
        WidgetText(text, colors.onSurface, if (small) WidgetSizes.rowText else WidgetSizes.titleText, maxLines, FontWeight.Bold)
    }
}

@Composable
internal fun WidgetText(text: String, color: ColorProvider, size: TextUnit = WidgetSizes.lineText, maxLines: Int = 1, weight: FontWeight = FontWeight.Normal) {
    Text(text, style = TextStyle(color = color, fontSize = size, fontWeight = weight), maxLines = maxLines) // design-exception: Glance text takes a GlanceTheme colour provider (a Locus palette role), not Compose colours
}

/** How wide a [WidgetTitle]'s text may be in a widget [widthDp] wide. */
internal fun titleWidth(widthDp: Float): Float {
    val mark = if (widthDp >= WidgetSizes.markWidth.value) WidgetSizes.mark.value + Spacing.sm.value else 0f
    return widthDp - 2 * WidgetSizes.side.value - mark
}

/** The lines [text] takes in bold [size] within [widthDp], measured with the phone's own font, which the launcher draws with. */
internal fun linesOf(context: Context, text: String, size: TextUnit, widthDp: Float): Int {
    val width = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, widthDp, context.resources.displayMetrics).toInt()
    return measured(context, text, size, width, Typeface.DEFAULT_BOLD).lineCount
}

/**
 * How much taller than [WidgetSizes]' heights a line is drawn: the font scale, and the app's language where its letters
 * are taller than Latin ones (Arabic).
 */
internal fun textScale(context: Context): Float {
    fun height(text: String) = measured(context, text, WidgetSizes.lineText, Int.MAX_VALUE / 2, Typeface.DEFAULT).height.toFloat()
    val letters = height(context.getString(R.string.widget_needs_you_nothing)) / height("A")
    return context.resources.configuration.fontScale * letters.coerceAtLeast(1f)
}

private fun measured(context: Context, text: String, size: TextUnit, width: Int, face: Typeface): StaticLayout {
    val paint = TextPaint().apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size.value, context.resources.displayMetrics)
        typeface = face
    }
    val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(1))
    // How tall Arabic lines are; below Android 9 a layout doesn't say.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) layout.setUseLineSpacingFromFallbacks(true)
    return layout.build()
}
