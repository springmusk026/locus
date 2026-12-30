package dev.locus.core.designsystem

import androidx.compose.ui.text.style.TextDirection
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.InfiniteRepeatableSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

// Tokens beyond Spacing and Radius (Theme.kt). Values come from what the code already used most; the
// counts are from the design audit (docs/design/design-system.md has the table and the reasoning).

/**
 * Icon and tile sizes. A plain `Icon` is [large] (24) by default; pass a size only to go smaller.
 * The audit found 16 (23 uses), 18 (22), 20 (13), 14 (8), 36 (8) and 32 (7): 14 and 18 fold into
 * [small] and [medium].
 */
object IconSize {
    /** Inline with body or label text: a chevron in a dense row, a chip's icon. */
    val small = 16.dp

    /** A trailing icon in a row, a status icon, an inline spinner. */
    val medium = 20.dp

    /** The default `Icon` size, and every icon in an `IconButton`. */
    val large = 24.dp

    /** The small coloured tile in a step or tool row ([AccentTile]). */
    val tileSmall = 28.dp

    /** A list row's leading tile ([IconTile], [ListRow]). */
    val tile = 36.dp

    /** A [ShapedIcon] in a row of a [JoinedList]. */
    val shaped = 44.dp

    /** The big tile above an empty or error state, and a [ShapedIcon] on a [StateSurface]. */
    val hero = 56.dp

    /** A state dot ([StatusDot]) or a chart legend's dot ([ChartLegend]). */
    val dot = 8.dp
}

/** Line widths. 0.5.dp was written out 12 times outside the design system; 1.5.dp three times. */
object Stroke {
    /** Card edges, dividers, chip outlines. */
    val hairline = 0.5.dp

    /** An outline that means something: selection, attention, a focused field. */
    val regular = 1.dp

    /** Spinners and progress rings. */
    val bold = 2.dp
}

/**
 * Alpha levels, so a tint is a decision rather than a number. These replace the 20 different
 * `copy(alpha = …)` values (0.035 to 0.85) found in feature code.
 */
object Emphasis {
    /** De-emphasised content that is still readable: a secondary icon, a faded line. */
    const val muted = 0.6f

    /** Content of a control that can't be used right now (Material's own value). */
    const val disabled = 0.38f

    /** A neutral fill behind an icon or a track: `onSurface` at this alpha. 0.04 to 0.06 all become this. */
    const val subtleFill = 0.06f

    /** A divider or edge drawn in a tone's colour rather than [StatusColors.hairline]. */
    const val hairline = 0.08f

    /** A tone's container ([Tone.container]): chips, tinted rows. */
    const val toneContainer = 0.14f

    /** The neutral tone's container, a little lighter so grey chips don't look dirty. */
    const val neutralContainer = 0.10f

    /** A tone's outline on a card that needs attention ([Banner]). */
    const val toneOutline = 0.35f

    /**
     * A chart's quieter series: the same hue as the main one, lighter, so two series read as one
     * thing split in two (tokens in and out, tool calls that worked and failed).
     */
    const val series = 0.4f
}

/**
 * Motion. One spring for things that move, and three durations for things that fade or fill. Compose
 * scales all of them by the system's animation speed, so "Remove animations" turns them off.
 */
object Motion {
    /** The one spring: settles quickly without bounce. Sliding selections, sheets, reordering. */
    fun <T> spring(): SpringSpec<T> = spring(dampingRatio = 0.86f, stiffness = 420f)

    /** Presses, toggles and small state changes. */
    const val QUICK_MS = 220

    /** Content appearing: entrances, expanding rows, crossfades. */
    const val STANDARD_MS = 320

    /** A value filling up: meters, rings. Slow enough to read the change. */
    const val SLOW_MS = 600

    /** Between items that enter one after another. */
    const val STAGGER_MS = 40

    /** The live dot's halo. It loops, and only while something is up. */
    const val PULSE_MS = 1400

    /**
     * One pass of the working sweep ([WorkingMark], [ShimmerText]): the mark's dot crossing its track and
     * the light crossing the label, left to right. It loops only while the work runs.
     */
    const val SWEEP_MS = 1800

    /** The working sweep: constant speed, so the light reads as travelling, not easing in and out. */
    fun <T> sweep(): InfiniteRepeatableSpec<T> = infiniteRepeatable(tween(SWEEP_MS, easing = LinearEasing), RepeatMode.Restart)

    val Easing: Easing = FastOutSlowInEasing

    fun <T> quick(): TweenSpec<T> = tween(QUICK_MS, easing = Easing)
    fun <T> standard(): TweenSpec<T> = tween(STANDARD_MS, easing = Easing)
    fun <T> slow(): TweenSpec<T> = tween(SLOW_MS, easing = Easing)
}

/**
 * Named type roles, so a screen says what text is rather than which Material slot it borrows. Colour
 * is separate: [SupportingText] pairs the supporting roles with the muted colour.
 */
object LocusType {
    /**
     * A page's own title, large, until it folds into the bar as [barTitle] ([LocusScreen]'s `largeTitle`). At a large font it
     * is the bar's size from the start: doubled, a page title would fill the screen.
     */
    val pageTitle: TextStyle @Composable @ReadOnlyComposable get() = if (isLargeFont()) barTitle else MaterialTheme.typography.displaySmall

    /** The one thing a neutral surface is about: the model in Settings. */
    val bigValue: TextStyle @Composable @ReadOnlyComposable get() = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold, lineHeight = BigValueLine)

    /** The title in a top bar, and a page's own once it folded into it. */
    val barTitle: TextStyle @Composable @ReadOnlyComposable get() = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)

    /** A sheet's title, a [StateHeader]'s and a large [SectionLabel]'s. */
    val screenTitle: TextStyle @Composable @ReadOnlyComposable get() = MaterialTheme.typography.titleLarge

    /** An empty or error state's title. */
    val stateTitle: TextStyle @Composable @ReadOnlyComposable get() = MaterialTheme.typography.titleMedium

    /** A card's or banner's title, and a section label. */
    val cardTitle: TextStyle @Composable @ReadOnlyComposable get() = MaterialTheme.typography.titleSmall

    /** A list row's title. */
    val rowTitle: TextStyle @Composable @ReadOnlyComposable get() = MaterialTheme.typography.bodyLarge

    /** The title of a row in a [JoinedList] that names a thing of the user's (a task, a file, a project). */
    val rowTitleStrong: TextStyle @Composable @ReadOnlyComposable get() = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium)

    /** A [MainButton]'s label. */
    val mainLabel: TextStyle @Composable @ReadOnlyComposable get() = MaterialTheme.typography.titleMedium

    /** Prose: the paragraphs of a message or a rendered document. Each reads in the direction of its own first letter. */
    val body: TextStyle @Composable @ReadOnlyComposable get() = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content)

    /** The line under a row's title, and body text in cards and sheets. */
    val rowSupporting: TextStyle @Composable @ReadOnlyComposable get() = MaterialTheme.typography.bodyMedium

    /** Notes, captions, help under a control. */
    val supporting: TextStyle @Composable @ReadOnlyComposable get() = MaterialTheme.typography.bodySmall

    /** Buttons, links, a status line. */
    val label: TextStyle @Composable @ReadOnlyComposable get() = MaterialTheme.typography.labelLarge

    /** Chips and pills. */
    val chip: TextStyle @Composable @ReadOnlyComposable get() = MaterialTheme.typography.labelMedium

    /** Times, sizes and ids. */
    val mono: TextStyle get() = MonoCaption

    /** Paths, addresses and one-line commands: [mono] that reads left to right even when a name in it is Arabic. */
    val path: TextStyle get() = PathCaption

    /** Code and command output. */
    val code: TextStyle get() = CodeTextStyle

    /** The command a [StateSurface] asks about: [code], larger. */
    val command: TextStyle get() = CommandText

    /** Prompts, templates and Markdown shown or typed as source: [code] whose paragraphs read by their own first letter. */
    val source: TextStyle get() = SourceText

    /** The one big number a screen is about (Insights' token total), in mono so it doesn't jitter as it changes. */
    val heroFigure: TextStyle get() = HeroFigure

    /** A figure in a row of figures on a card ("Requests 1.2k"), mono at title size. */
    val figure: TextStyle @Composable @ReadOnlyComposable get() = MaterialTheme.typography.titleLarge.copy(fontFamily = CodeFont.family, textDirection = TextDirection.ContentOrLtr)
}

private val SourceText = CodeTextStyle.copy(textDirection = TextDirection.ContentOrLtr)

private val CommandText = CodeTextStyle.copy(fontSize = 15.sp, lineHeight = 22.sp)

/** [LocusType.bigValue]'s line height: tighter than the slot's, since it is one short line. */
private val BigValueLine = 34.sp

private val PathCaption = MonoCaption.copy(textDirection = TextDirection.Ltr)

private val HeroFigure = TextStyle(fontFamily = CodeFont.family, fontWeight = FontWeight.SemiBold, fontSize = 40.sp, lineHeight = 44.sp, textDirection = TextDirection.ContentOrLtr)

/**
 * Muted text that supports something else: a note, a caption, a path. Replaces the hand-written pair
 * of a style and `onSurfaceVariant` (98 copies). [style] is [LocusType.supporting] by default; use
 * [LocusType.rowSupporting] for body-sized help or [LocusType.mono] for paths and times.
 */
@Composable
fun SupportingText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocusType.supporting,
    maxLines: Int = Int.MAX_VALUE,
    textAlign: TextAlign? = null,
    /** False for text that scrolls sideways rather than wrapping: a stack trace, a long command. */
    softWrap: Boolean = true,
    /** Where a line that doesn't fit is cut: at its end, or in the middle for a path whose file name matters. */
    overflow: TextOverflow = TextOverflow.Ellipsis,
    /** Told how the text was laid out, for a caller that offers the rest when [maxLines] cut it. */
    onTextLayout: ((androidx.compose.ui.text.TextLayoutResult) -> Unit)? = null,
) {
    Text(
        text,
        modifier,
        style = style.directedBy(text),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = maxLines,
        overflow = overflow,
        textAlign = textAlign,
        softWrap = softWrap,
        onTextLayout = onTextLayout,
    )
}

/** [SupportingText] for styled text: a count with one span in a tone's colour, a highlighted match. */
@Composable
fun SupportingText(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    style: TextStyle = LocusType.supporting,
    maxLines: Int = Int.MAX_VALUE,
    textAlign: TextAlign? = null,
) {
    Text(
        text,
        modifier,
        style = style.directedBy(text),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        textAlign = textAlign,
    )
}

/**
 * A command or path inside a sentence: [LocusType.code]'s font at the sentence's own size and colour,
 * without the sentence's letter spacing, which would spread a monospace run apart.
 */
val InlineCode: SpanStyle = SpanStyle(fontFamily = CodeTextStyle.fontFamily, letterSpacing = 0.sp)

/**
 * Inline code in rendered Markdown (a chat reply's `payment_method_types`): a tight rounded chip around the
 * code's own glyphs, not a block as tall as the line, so a paragraph with several spans has no grey bars and
 * its lines keep their rhythm. The code is mono at [scale] of the sentence's size (13sp mono in 16sp prose
 * read as smaller type, not as code); the chip sits [padH] beyond the glyphs at the sides and [padV] above
 * and below, with [radius] corners, in [fill]. Drawn by core/markdown's inline-code painter.
 */
object InlineCodeChip {
    /** The code's size against the sentence's: mono runs wide, so a little under 1 matches the prose. */
    const val scale = 0.9f

    /** 2dp: enough to clear the glyphs without pushing into the words beside them. */
    val padH = 2.dp

    /** 1dp: the chip hugs the glyphs, so it stays inside the line's height and lines never touch. */
    val padV = 1.dp

    /** 4dp: a chip about 20dp tall reads as rounded, not as a pill. Smaller than [Radius.chip] (8dp), which makes it a capsule. */
    val radius = 4.dp

    /**
     * The renderer pads inline code with a space at each end; at this size a mono space is about 3.6sp wide,
     * just past [padH], so the chip clears the words beside it without a whole word gap ("`foo` , so").
     */
    val edgeSpace = 6.sp

    /** A neutral fill, the same as [CodeSurface]'s, so inline and block code read as one thing. */
    val fill: androidx.compose.ui.graphics.Color
        @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill)

    /** The span style: mono at [scale], without the sentence's letter spacing. */
    val style: TextStyle = TextStyle(fontFamily = CodeTextStyle.fontFamily, fontSize = scale.em, letterSpacing = 0.sp)
}

/**
 * [text] with each `backticked` run set in [InlineCode] and its backticks dropped, for Locus's own
 * strings that name a command ("Run `npm test …`"). A backtick without a partner stays as it is.
 */
fun codeSpans(text: String): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < text.length) {
        val open = text.indexOf('`', i)
        val close = if (open < 0) -1 else text.indexOf('`', open + 1)
        if (close < 0) {
            append(text, i, text.length)
            break
        }
        append(text, i, open)
        withStyle(InlineCode) { append(text, open + 1, close) }
        i = close + 1
    }
}

/** Minimum sizes. Anything tappable is at least [touchTarget] in both directions. */
object Sizes {
    /** Material's minimum touch target. Small visuals (a chip, a link) keep it with padding. */
    val touchTarget = 48.dp

    /** A [MainButton]: the one main action of a screen or a [StateSurface] (Material's medium button). */
    val mainButton = 56.dp

    /** A door of a [JoinedBar]: an icon over its name. */
    val door = 72.dp

    /** A [ListRow]'s minimum height, so every list has the same rhythm. */
    val row = 56.dp

    /** The bar a [LocusSheet]'s drag handle draws, Material's size; its touch area is [touchTarget] square. */
    val sheetHandleWidth = 32.dp
    val sheetHandleThickness = 4.dp

    /** The widest a paragraph gets in a centred state or info card, so lines stay readable. */
    val readable = 320.dp

    /**
     * The tallest a list or a preview gets inside a card or a sheet before it scrolls on its own: a
     * model suggestion list under a field, the plan's steps, a sent file's preview. Taller and it pushes
     * the rest of the sheet off the screen.
     */
    val inlineScroll = 240.dp

    /** The most a sheet's problem line takes before it scrolls: about seven lines (it grows with the font), so the form stays in view. */
    val sheetProblem = 120.dp

    /**
     * The tallest the report sheet's preview of what's sent gets before it scrolls on its own. Taller than
     * [inlineScroll], since the preview is what the sheet is for and is read in full before sending.
     */
    val reportPreview = 320.dp

    /**
     * The time column of a timeline row (Activity's calls), so times line up from row to row. Callers
     * widen it with the font scale (up to 2×), or a large font cuts the time to "7:1…".
     */
    val timelineTime = 64.dp

    /** The least a timeline row's duration column gets, so durations line up; widened with the font scale like [timelineTime]. */
    val timelineDuration = 44.dp

    /** A compact three-way [Segmented] beside a row's label: Allow / Ask / Deny for a tool. */
    val policySegmented = 156.dp

    /** A short number box inside a sentence ("every [2] days"): four digits at a large font. */
    val numberBox = 88.dp

    /**
     * The widest the app's content gets on a tablet or in landscape; it stays centred beyond this
     * rather than stretching edge to edge. Material's expanded-width breakpoint ([WidthClass.Expanded]).
     */
    val contentMax = 840.dp

    /** Material's medium-width breakpoint: a window this wide or wider is [WidthClass.Medium] (docs/design/adaptive-layout.md). */
    val mediumWidth = 600.dp

    /**
     * The shortest window that gets two panes ([twoPaneOf]): Material's medium height breakpoint. Shorter (a phone
     * in landscape) and one screen shows at a time, however wide.
     */
    val twoPaneMinHeight = 480.dp

    /** The chat list beside an open chat at expanded width ([ListDetailPanes]): a phone's width, so home reads as on a phone. */
    val listPane = 360.dp
}
