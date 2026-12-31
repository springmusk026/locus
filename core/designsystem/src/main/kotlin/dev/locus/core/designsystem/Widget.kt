package dev.locus.core.designsystem

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The home-screen widget's few fixed sizes. Glance draws with RemoteViews, so it can't read
 * [LocusType] or `MaterialTheme.shapes`; its colours come from [LocusLightColors] and [LocusDarkColors],
 * and its sizes from here, so the widget still takes nothing from a literal in feature code.
 */
object WidgetSizes {
    /** The widget's corner before Android 12; from then on it's the phone's own (`system_app_widget_background_radius`). */
    val corner = 28.dp

    /** Above and below the content. */
    val padding = 12.dp

    /** Between the widget's sides and its content: a [corner] this round needs more there. */
    val side = 16.dp

    /** The state's shape beside the title: Locus's mark on it. */
    val mark = 26.dp

    /** Below this width the title gets the room of the [mark]. */
    val markWidth = 180.dp

    /** What the widget says first, bold (Glance can't take a Compose TextStyle). */
    val titleText = 18.sp

    /** The usage widget's figure, today's spend, and the size it falls back to where that's too wide. */
    val headlineText = 28.sp
    val headlineSmallText = 22.sp

    /** A row's title and Ask Locus. */
    val rowText = 14.sp
    val buttonText = 16.sp

    /** The latest task result under the status (between bodySmall and bodyMedium, like [MonoCaption]). */
    val lineText = 13.sp

    // How tall each part is drawn, at font scale 1, so a widget shows only the lines that fit its size
    // (RemoteViews can't measure text for us). A little over the fonts' own line heights, to be safe.

    /** One line of [lineText]. */
    val line = 18.dp

    /** One line of [titleText]. */
    val titleLine = 24.dp

    /** The usage widget's figure ([headlineText]). */
    val headlineLine = 34.dp

    /** One more line of it in [headlineSmallText]. */
    val headlineSmallLine = 28.dp

    /** Ask Locus: a full touch target, and what it may shrink to where the words above need the room. */
    val button = 48.dp
    val buttonMin = 40.dp

    /** The usage widget's seven-day strip: its least and most height (it takes the room left between), a day with no use, and the space between days. */
    val stripHeight = 32.dp
    val stripMaxHeight = 72.dp
    val barMin = 2.dp
    val barGap = 3.dp

    /** A bar's corner. */
    val barCorner = 4.dp
}

/**
 * The colours of a [StateSurface] for a home-screen widget, light and dark: Glance's colours can't come from a composition.
 * [fill] is the whole widget, [strong] the state's shape on it, [words] the text that names the state.
 */
class WidgetFill internal constructor(tone: Tone) {
    val fill: Pair<Color, Color> = LightStatus.fillOf(tone) to DarkStatus.fillOf(tone)
    val strong: Pair<Color, Color> = LightStatus.strongOf(tone) to DarkStatus.strongOf(tone)
    val words: Pair<Color, Color> = LightStatus.wordsOf(tone) to DarkStatus.wordsOf(tone)

    companion object {
        /** Something waits for the user. */
        val Waiting = WidgetFill(Tone.Caution)

        /** Something is at its limit and stopped. */
        val Stopped = WidgetFill(Tone.Critical)
    }
}

private fun StatusColors.fillOf(tone: Tone) = if (tone == Tone.Critical) criticalFill else cautionFill
private fun StatusColors.strongOf(tone: Tone) = if (tone == Tone.Critical) critical else caution
private fun StatusColors.wordsOf(tone: Tone) = if (tone == Tone.Critical) onCriticalContainer else onCautionContainer
