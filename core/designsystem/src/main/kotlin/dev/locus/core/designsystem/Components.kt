package dev.locus.core.designsystem

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.LayoutDirection
import java.util.Locale
import android.content.res.Resources
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.isUnspecified
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

// ---------------------------------------------------------------------------------------------
// Meaning
// ---------------------------------------------------------------------------------------------

/**
 * What a status colour says. Brand is the accent ("Locus / your choice"); Live is running or done
 * well; Caution needs the user; Critical went wrong; Info is worth knowing and needs nothing.
 */
enum class Tone { Neutral, Brand, Live, Caution, Critical, Info }

@Composable
fun Tone.color(): Color = when (this) {
    Tone.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
    Tone.Brand -> MaterialTheme.colorScheme.primary
    Tone.Live -> Locus.colors.live
    Tone.Caution -> Locus.colors.caution
    Tone.Critical -> Locus.colors.critical
    Tone.Info -> Locus.colors.info
}

/** The tone's soft tint, for a chip or a tinted row. Translucent, so it works on any surface. */
@Composable
fun Tone.container(): Color =
    color().copy(alpha = if (this == Tone.Neutral) Emphasis.neutralContainer else Emphasis.toneContainer)

/** Text and icons on [container]: at least 4.5:1 in both themes (see [StatusColors]). */
@Composable
fun Tone.onContainer(): Color = when (this) {
    Tone.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
    Tone.Brand -> MaterialTheme.colorScheme.primary
    Tone.Live -> Locus.colors.onLiveContainer
    Tone.Caution -> Locus.colors.onCautionContainer
    Tone.Critical -> Locus.colors.onCriticalContainer
    Tone.Info -> Locus.colors.onInfoContainer
}

/**
 * Fades and lifts content in the first time it appears, staggered by [order]. Only the first
 * screenful animates; anything further down appears as-is so scrolling never waits on motion.
 *
 * Once per visit: the flag is saved with the screen, so content that comes back (Back from a chat, a card scrolled
 * out of a list and in again, a rotation) is simply there. With Remove animations it is there from the first frame.
 */
fun Modifier.entrance(order: Int): Modifier = composed {
    val progress = rememberEntrance(order) ?: return@composed Modifier
    val lift = with(LocalDensity.current) { 6.dp.toPx() }
    graphicsLayer {
        alpha = progress.value
        translationY = (1f - progress.value) * lift
        val scale = 0.985f + 0.015f * progress.value
        scaleX = scale
        scaleY = scale
    }
}

/** How far [entrance] has come, 0 to 1; null when there is nothing to play: it's here already. */
@Composable
internal fun rememberEntrance(order: Int): State<Float>? {
    var entered by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    // Previews and screenshot renders show the settled screen, not the first frame of the fade.
    val inspecting = LocalInspectionMode.current
    val progress = remember {
        val still = inspecting || animationsOff(context.contentResolver)
        if (entered || still || order > LAST_ENTRANCE) null else Animatable(0f)
    } ?: return null
    LaunchedEffect(Unit) {
        entered = true
        // The wait is part of the animation, so the system's animation speed scales it too.
        progress.animateTo(1f, tween(Motion.STANDARD_MS, delayMillis = order * Motion.STAGGER_MS, easing = Motion.Easing))
    }
    return progress.asState()
}

/** The last place in line that still enters; what comes after is below the first screenful. */
private const val LAST_ENTRANCE = 8

/** A slight press-in for custom tappable surfaces. */
fun Modifier.pressable(onClick: () -> Unit, enabled: Boolean = true): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.98f else 1f, Motion.quick(), label = "press")
    graphicsLayer { scaleX = scale; scaleY = scale }
        .clickable(interactionSource = source, indication = androidx.compose.material3.ripple(), enabled = enabled, onClick = onClick)
}

// ---------------------------------------------------------------------------------------------
// Surfaces
// ---------------------------------------------------------------------------------------------

/**
 * The one card. Neutral fill and a hairline edge; [glow] adds a soft light in the top-left corner
 * in the colour of what the card is about (one per screen at most). [outline] marks selection or
 * a card that needs attention.
 */
@Composable
fun LocusCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    glow: Color? = null,
    outline: Color? = null,
    contentPadding: PaddingValues = CardPadding,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(Radius.card)
    val dark = Locus.isDark
    val glowAlpha = if (dark) 0.20f else 0.10f
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Locus.colors.card)
            .then(
                if (glow != null) Modifier.drawBehind {
                    drawRect(Brush.radialGradient(listOf(glow.copy(alpha = glowAlpha), Color.Transparent), center = Offset.Zero, radius = size.maxDimension * 0.9f))
                } else Modifier,
            )
            .border(if (outline != null) Stroke.regular else Stroke.hairline, outline ?: Locus.colors.hairline, shape)
            .then(if (onClick != null) Modifier.pressable(onClick) else Modifier)
            .padding(contentPadding),
        content = content,
    )
}

/**
 * A [LocusCard]'s inset: [Spacing.lg] at the sides, the same as a [ListRow]'s, so a card's text starts
 * where a [SectionLabel] above it and the rows of a [CardGroup] next to it do; [Spacing.md] top and bottom.
 */
val CardPadding = PaddingValues(horizontal = Spacing.lg, vertical = Spacing.md)

/** A card holding a list of [ListRow]s separated by inset hairlines. */
@Composable
fun CardGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    LocusCard(modifier, contentPadding = PaddingValues(0.dp), content = content)
}

@Composable
fun GroupDivider(inset: Dp = Spacing.lg) {
    Box(Modifier.padding(start = inset).fillMaxWidth().height(Stroke.hairline).background(Locus.colors.hairline))
}

/**
 * The one list row: optional leading tile, a title, a secondary line, and a trailing slot for a
 * status, value or chevron. 56dp minimum so every list has the same rhythm.
 *
 * With [enabled] false the row can't be tapped, TalkBack says it's disabled, and its content fades
 * to [Emphasis.disabled].
 *
 * With [selected] the row's item is the one open beside the list ([ListDetailPanes]): the row sits on the
 * scheme's secondary container, clipped by the card it's in, and TalkBack says it's selected.
 *
 * [strong] is for a row of a [JoinedList] that names a thing of the user's (a task, a project, a file): its title is a
 * step heavier. A row that names a place or an offer stays regular.
 */
@Composable
fun ListRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    subtitleMaxLines: Int = 1,
    meta: (@Composable () -> Unit)? = null,
    titleMaxLines: Int = if (isLargeFont()) 2 else 1,
    enabled: Boolean = true,
    selected: Boolean = false,
    strong: Boolean = false,
) = ListRow(AnnotatedString(title), modifier, subtitle, onClick, leading, trailing, subtitleMaxLines, meta, titleMaxLines, enabled, selected, strong)

/** [ListRow] with a styled title: a command in [InlineCode] ([codeSpans]). */
@Composable
fun ListRow(
    title: AnnotatedString,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    subtitleMaxLines: Int = 1,
    meta: (@Composable () -> Unit)? = null,
    titleMaxLines: Int = if (isLargeFont()) 2 else 1,
    enabled: Boolean = true,
    selected: Boolean = false,
    strong: Boolean = false,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = Sizes.row)
            // The row's item is open beside the list: washed, and TalkBack says "selected". Other rows say nothing.
            .then(if (selected) Modifier.background(MaterialTheme.colorScheme.secondaryContainer).semantics { this.selected = true } else Modifier)
            .then(
                when {
                    onClick != null -> Modifier.clickable(enabled = enabled, onClick = onClick)
                    !enabled -> Modifier.semantics { disabled() }
                    else -> Modifier
                },
            )
            .padding(horizontal = Spacing.lg, vertical = Spacing.md)
            .alpha(if (enabled) 1f else Emphasis.disabled),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Box(Modifier.width(Spacing.md))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
            val style = if (strong) LocusType.rowTitleStrong else LocusType.rowTitle
            Text(title, Modifier.rowTitle(), style = style.directedBy(title), maxLines = rowTitleLines(titleMaxLines), overflow = TextOverflow.Ellipsis)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodyMedium.directedBy(subtitle),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = subtitleMaxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            meta?.invoke()
        }
        if (trailing != null) {
            Box(Modifier.width(Spacing.sm))
            Row(
                Modifier.atMostShare(TRAILING_SHARE),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                content = trailing,
            )
        }
    }
}

/**
 * [ShapedIcon] at a [ListRow]'s own size: quiet, where colour would carry no meaning. [tint] colours the icon alone; the
 * accent's also takes the accent's container. [contentDescription] is read by TalkBack.
 */
@Composable
fun IconTile(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    size: Dp = IconSize.tile,
    tint: Color = Color.Unspecified,
    contentDescription: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val tone = if (tint == colors.primary) Tone.Brand else Tone.Neutral
    if (tint.isUnspecified || tone == Tone.Brand) {
        ShapedIcon(icon, modifier, tone, size = size, contentDescription = contentDescription)
    } else {
        IconInShape(icon, colors.secondaryContainer, tint, tone.iconShape(), size, modifier, contentDescription)
    }
}

/**
 * How far a [SectionLabel] and a [SectionNote] start in from the column they're in. On a screen it's
 * [Spacing.lg], where a card's rows start their content, so label, note and rows line up. A [LocusSheet]
 * sets it to zero: there the title, the subtitle and every line of text share the sheet's own edge, and
 * cards hang from it.
 */
val LocalSectionInset = staticCompositionLocalOf { Spacing.lg }

/**
 * Section title above a card: sentence case, quiet, with an optional action on the right. Its text
 * starts [LocalSectionInset] in, so label and rows line up on a screen and label and title in a sheet.
 *
 * [large] is the heading of a [JoinedList]: bigger, in the page's own colour, half a step in from the list's edge. Screens
 * take it as they move to the joined look; the small one goes with the last of them.
 */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier, action: String? = null, large: Boolean = false, onAction: (() -> Unit)? = null) {
    val hasAction = action != null && onAction != null
    // The action is a full touch target (48dp tall); the row's own top and bottom gaps shrink to
    // make room, so the label lands within a couple of dp of where it sits without one.
    Row(
        modifier.fillMaxWidth().padding(
            start = if (large) Spacing.sm else LocalSectionInset.current,
            end = Spacing.sm,
            top = if (hasAction) Spacing.md else Spacing.xl,
            bottom = if (hasAction) Spacing.xxs else if (large) Spacing.md else Spacing.sm,
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // A heading, so TalkBack can jump between a long page's sections.
        Text(
            text,
            style = (if (large) LocusType.screenTitle else LocusType.cardTitle).directedBy(text),
            color = if (large) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        if (action != null && onAction != null) {
            Box(
                Modifier.clip(RoundedCornerShape(Radius.chip)).clickable(onClick = onAction)
                    .sizeIn(minWidth = Sizes.touchTarget, minHeight = Sizes.touchTarget).padding(horizontal = Spacing.sm),
                contentAlignment = Alignment.Center,
            ) {
                Text(action, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

/** One line of help under a section label or a card, on the [SectionLabel]'s column ([LocalSectionInset]). */
@Composable
fun SectionNote(text: String, modifier: Modifier = Modifier) {
    val inset = LocalSectionInset.current
    Text(
        text,
        modifier.padding(start = inset, end = inset, bottom = Spacing.sm),
        style = MaterialTheme.typography.bodySmall.directedBy(text),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

// ---------------------------------------------------------------------------------------------
// State
// ---------------------------------------------------------------------------------------------

/**
 * A state dot. Only a live dot moves, and only while something is up (a service, a mode). Locus doing
 * something now is the [WorkingMark] or [WorkingStatusLine], not this dot.
 */
@Composable
fun StatusDot(tone: Tone, modifier: Modifier = Modifier, size: Dp = IconSize.dot) {
    val color = tone.color()
    if (tone == Tone.Live) {
        val t = rememberInfiniteTransition(label = "live")
        val halo = t.animateFloat(0f, 1f, infiniteRepeatable(tween(Motion.PULSE_MS, easing = Motion.Easing), RepeatMode.Restart), label = "halo")
        Box(modifier.size(size * 2), contentAlignment = Alignment.Center) {
            // The halo grows from the dot's size to twice it as it fades. Read only in the layer, so a frame
            // redraws it without recomposing or measuring the dot again.
            Box(
                Modifier.size(size).graphicsLayer {
                    val h = halo.value
                    scaleX = 1f + h
                    scaleY = 1f + h
                    alpha = 0.45f * (1f - h)
                }.background(color, CircleShape),
            )
            Box(Modifier.size(size).background(color, CircleShape))
        }
    } else {
        Box(modifier.size(size).background(color, CircleShape))
    }
}

/**
 * A short state label: "Needs review", "Connected", "Failed". The status variant of [LocusChip];
 * new code can call `LocusChip(text, tone = …)` directly.
 */
@Composable
fun StatusPill(text: String, tone: Tone, modifier: Modifier = Modifier, dot: Boolean = false) {
    LocusChip(text, modifier, tone = tone, dot = dot)
}

/** "What's happening right now" in one line: a dot and a sentence. */
@Composable
fun StatusLine(text: String, tone: Tone, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        StatusDot(tone, size = 7.dp)
        Text(
            text,
            Modifier.padding(start = if (tone == Tone.Live) Spacing.xxs else Spacing.sm),
            style = MaterialTheme.typography.labelLarge.directedBy(text),
            // Text in a tone takes its on-container shade, which reaches 4.5:1 on the background too.
            color = if (tone == Tone.Neutral) MaterialTheme.colorScheme.onSurfaceVariant else tone.onContainer(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * A banner that needs the user: a small surface filled with its state, actions on the right, or
 * under the text with [actionsBelow]. Its text is never cut short: a warning is read whole. Actions
 * move under text that is longer than two short lines, or at a large font, so the text keeps its width.
 * [onDismiss] adds a close button at the header's end.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Banner(
    text: String,
    tone: Tone,
    modifier: Modifier = Modifier,
    title: String? = null,
    actionsBelow: Boolean = false,
    onDismiss: (() -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    // Dismiss sits in the header, at the top end, never alone on a row under the actions.
    val dismiss = @Composable {
        if (onDismiss != null) {
            IconButton(onClick = onDismiss) { Icon(LocusIcons.Close, contentDescription = stringResource(R.string.common_dismiss), modifier = Modifier.size(IconSize.medium)) }
        }
    }
    val below = actionsBelow || (actions != null && (text.length > BANNER_SIDE_ACTION_CHARS || LocalDensity.current.fontScale > 1.3f))
    JoinedPiece(0, 1, modifier, color = tone.fill()) {
        Column(Modifier.padding(CardPadding)) {
            val body = @Composable { textModifier: Modifier ->
                Column(textModifier, verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                    if (title != null) Text(title, style = MaterialTheme.typography.titleSmall.directedBy(title))
                    Text(
                        text,
                        style = MaterialTheme.typography.bodyMedium.directedBy(text),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (below) {
                if (onDismiss != null) {
                    Row(verticalAlignment = Alignment.Top) {
                        body(Modifier.weight(1f).padding(top = Spacing.xs))
                        dismiss()
                    }
                } else {
                    body(Modifier.fillMaxWidth())
                }
                if (actions != null) {
                    // Wraps onto a second line rather than squeezing a label to a letter a line (200% font).
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) { actions() }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    body(Modifier.weight(1f))
                    // Sized to the buttons' own (intrinsic) width, so actions that ask for the full width (a FlowRow with
                    // fillMaxWidth) can't take the row before the text is measured: a backup banner's message was left one
                    // letter wide. The text keeps everything else.
                    if (actions != null) {
                        Row(
                            Modifier.padding(start = Spacing.sm).width(IntrinsicSize.Max),
                            verticalAlignment = Alignment.CenterVertically,
                            content = actions,
                        )
                    }
                    dismiss()
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Controls
// ---------------------------------------------------------------------------------------------

/**
 * A pill segmented control with a sliding selection. Used for tabs and for three-way choices
 * like Allow / Ask / Deny, so every switcher in the app looks and moves the same.
 *
 * When a label doesn't fit its equal share of the width (a large font, a long label), the options
 * become a row of pills sized to their labels that scrolls sideways, so every label is read whole.
 */
@Composable
fun Segmented(
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    selectedTint: @Composable (Int) -> Color? = { null },
) {
    // Grows with the user's font size so labels never clip.
    val height = (if (compact) 32.dp else 40.dp) * LocalDensity.current.fontScale.coerceIn(1f, 2f)
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill)
    val style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    val haptics = rememberLocusHaptics()
    // A tick only when the choice moves: tapping the selected option changes nothing.
    val select: (Int) -> Unit = { i -> haptics.takeIf { i != selected }?.tick(); onSelect(i) }
    // The track draws at [height]; minimumInteractiveComponentSize keeps a 48dp touch row around it, which
    // each segment's touches extend into (Material's segmented buttons do the same).
    BoxWithConstraints(modifier.minimumInteractiveComponentSize().height(height).clip(Radius.pill).background(track).padding(3.dp)) {
        val segment = maxWidth / options.size
        val segmentPx = with(LocalDensity.current) { (segment - Spacing.sm * 2).toPx() }
        val fits = remember(options, style, segmentPx) { options.all { measurer.measure(it, style, maxLines = 1).size.width <= segmentPx } }
        val labelColor: @Composable (Int) -> Color = { i ->
            if (i == selected) selectedTint(i) ?: MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
        }
        if (fits) {
            val offset by animateDpAsState(segment * selected, Motion.spring(), label = "segment")
            Box(
                Modifier.offset { IntOffset(offset.roundToPx(), 0) }.width(segment).fillMaxHeight()
                    .background(Locus.colors.raised, Radius.pill)
                    .border(Stroke.hairline, Locus.colors.hairline, Radius.pill),
            )
            Row(Modifier.fillMaxSize()) {
                options.forEachIndexed { i, label ->
                    val isSelected = i == selected
                    Box(
                        Modifier.weight(1f).fillMaxHeight().clip(Radius.pill)
                            .semantics { role = Role.Tab; this.selected = isSelected }
                            .clickable { select(i) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(label, style = style, color = labelColor(i), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        } else {
            ScrollingSegments(options, selected, select, style, labelColor)
        }
    }
}

/** [Segmented] when a label doesn't fit its share: pills as wide as their labels in a row that scrolls, the chosen one in view. */
@Composable
private fun ScrollingSegments(options: List<String>, selected: Int, onSelect: (Int) -> Unit, style: TextStyle, color: @Composable (Int) -> Color) {
    val scroll = rememberScrollState()
    var chosen by remember { mutableStateOf<IntRange?>(null) }
    KeepInView(chosen, scroll)
    Row(Modifier.fillMaxSize().horizontalScroll(scroll)) {
        options.forEachIndexed { i, label ->
            val isSelected = i == selected
            Box(
                Modifier.fillMaxHeight()
                    .then(if (isSelected) Modifier.onPlaced { val x = it.positionInParent().x.roundToInt(); chosen = x..x + it.size.width } else Modifier)
                    .clip(Radius.pill)
                    .then(
                        if (isSelected) {
                            Modifier.background(Locus.colors.raised, Radius.pill).border(Stroke.hairline, Locus.colors.hairline, Radius.pill)
                        } else {
                            Modifier
                        },
                    )
                    .semantics { role = Role.Tab; this.selected = isSelected }
                    .clickable { onSelect(i) }
                    .padding(horizontal = Spacing.md),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, style = style, color = color(i), maxLines = 1, softWrap = false)
            }
        }
    }
}

/** Scrolls a row of options sideways so the [chosen] one, by its place in the row, is in the middle: it is never out of sight. */
@Composable
private fun KeepInView(chosen: IntRange?, scroll: ScrollState) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    LaunchedEffect(chosen, scroll.viewportSize, scroll.maxValue) {
        chosen ?: return@LaunchedEffect
        val middle = (chosen.first + chosen.last) / 2
        // Read from the right, the scroll counts from the row's right end.
        val from = if (rtl) scroll.viewportSize + scroll.maxValue - middle else middle
        scroll.scrollTo((from - scroll.viewportSize / 2).coerceIn(0, scroll.maxValue))
    }
}

/**
 * The standard top bar: back, a title, an optional [subtitle] (one muted line: a project, a count, a
 * URL) or a custom [status] line under it, and actions. The title is marked as a heading for TalkBack.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocusTopBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    status: (@Composable () -> Unit)? = null,
    subtitle: String? = null,
    /** The icon [onBack] shows: a close icon for a mode the bar ends (a selection), not leaving the screen. */
    backIcon: ImageVector = LocusIcons.Back,
    /** What [backIcon] says to TalkBack; "Back" when null. */
    backLabel: String? = null,
    /** The title is announced as it changes (a selection's count). */
    liveTitle: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
) {
    TopAppBar(
        modifier = modifier,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background, scrolledContainerColor = MaterialTheme.colorScheme.background),
        navigationIcon = { if (onBack != null) IconButton(onClick = onBack) { Icon(backIcon, contentDescription = backLabel ?: stringResource(R.string.common_back)) } },
        title = {
            Column(if (onBack == null) Modifier.reachUnderActions() else Modifier) {
                Text(
                    title,
                    Modifier.semantics {
                        heading()
                        if (liveTitle) liveRegion = LiveRegionMode.Polite
                    },
                    style = LocusType.barTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) SupportingText(subtitle, maxLines = 1)
                status?.invoke()
            }
        },
        actions = actions,
    )
}

/**
 * Lets a top bar's title without a back button run on under the empty edge of the first action button, 8dp of it. Material
 * 3 1.5 takes the title's own inset off its width, which wraps Home's status line on a 360dp phone; before, the text had
 * this room.
 */
private fun Modifier.reachUnderActions(): Modifier = layout { measurable, constraints ->
    val reach = if (constraints.hasBoundedWidth) Spacing.sm.roundToPx() else 0
    val title = measurable.measure(constraints.copy(maxWidth = constraints.maxWidth + reach))
    layout(title.width.coerceAtMost(constraints.maxWidth), title.height) { title.placeRelative(0, 0) }
}

// ---------------------------------------------------------------------------------------------
// Empty and loading
// ---------------------------------------------------------------------------------------------

/** Centered message for empty lists, with an optional icon above and action below. */
@Composable
fun EmptyState(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier.fillMaxSize().padding(Spacing.xxl),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (icon != null) IconTile(icon, Modifier.padding(bottom = Spacing.lg).entrance(0), size = IconSize.hero)
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center, modifier = Modifier.entrance(1))
        Text(
            body,
            modifier = Modifier.padding(top = Spacing.sm).widthIn(max = Sizes.readable).entrance(2),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (action != null) Column(Modifier.padding(top = Spacing.xl).entrance(3)) { action() }
    }
}

/**
 * For long lazy lists that should still look like one [CardGroup]: each row draws its own slice of
 * the card, rounded only at the group's first and last row.
 */
fun Modifier.cardSegment(index: Int, count: Int): Modifier = composed {
    val r = Radius.card
    val shape = RoundedCornerShape(
        topStart = if (index == 0) r else 0.dp,
        topEnd = if (index == 0) r else 0.dp,
        bottomStart = if (index == count - 1) r else 0.dp,
        bottomEnd = if (index == count - 1) r else 0.dp,
    )
    clip(shape).background(Locus.colors.card).border(Stroke.hairline, Locus.colors.hairline, shape)
}

// ---------------------------------------------------------------------------------------------
// Tokens
// ---------------------------------------------------------------------------------------------

/** 942 → "942", 12_400 → "12.4k", 1_000_000 → "1M", 1_087_500_000 → "1.1B", in the app's language. */
fun compactCount(resources: Resources, n: Long): String = when {
    n < 1_000 -> wholeNumber(resources, n)
    n < 100_000 -> resources.getString(R.string.designsystem_count_thousands, oneDecimal(resources, n / 1_000.0))
    n < 1_000_000 -> resources.getString(R.string.designsystem_count_thousands, wholeNumber(resources, n / 1_000))
    n < 100_000_000 -> resources.getString(R.string.designsystem_count_millions, oneDecimal(resources, n / 1_000_000.0))
    n < 1_000_000_000 -> resources.getString(R.string.designsystem_count_millions, wholeNumber(resources, n / 1_000_000))
    else -> resources.getString(R.string.designsystem_count_billions, oneDecimal(resources, n / 1_000_000_000.0))
}

/**
 * [compactCount] in English ("12.4k"), for a line that is still put together in English. Screens use
 * [compactCount], which follows the app's language.
 */
fun compactCountEnglish(n: Long): String = when {
    n < 1_000 -> "$n"
    n < 100_000 -> "%.1fk".format(Locale.ROOT, n / 1_000.0).replace(".0k", "k")
    n < 1_000_000 -> "${n / 1_000}k"
    n < 100_000_000 -> "%.1fM".format(Locale.ROOT, n / 1_000_000.0).replace(".0M", "M")
    n < 1_000_000_000 -> "${n / 1_000_000}M"
    else -> "%.1fB".format(Locale.ROOT, n / 1_000_000_000.0).replace(".0B", "B")
}

/** [compactCount] in the composition's resources. */
@Composable
@ReadOnlyComposable
fun compactCount(n: Long): String = compactCount(LocalResources.current, n)

/** [n] in the digits of the app's language, as `%d` in a resource writes them, so one line never mixes ٣ and 3. */
internal fun wholeNumber(resources: Resources, n: Long): String = String.format(resources.configuration.locales[0], "%d", n)

/** 12.4 → "12.4", 12.0 → "12", as the app's language writes it ("12,4" in Spanish). */
private fun oneDecimal(resources: Resources, value: Double): String = when {
    "%.1f".format(Locale.ROOT, value).endsWith(".0") -> wholeNumber(resources, Math.round(value))
    else -> "%.1f".format(resources.configuration.locales[0], value)
}

/** Colour for how full something is: brand, then caution from 80%, critical from 95%. */
@Composable
fun levelColor(fraction: Float): Color = when {
    fraction >= 0.95f -> Locus.colors.critical
    fraction >= 0.80f -> Locus.colors.caution
    else -> MaterialTheme.colorScheme.primary
}

/** A small ring showing how much of the context window is used; an empty track when unknown. */
@Composable
fun ContextRing(fraction: Float?, modifier: Modifier = Modifier, size: Dp = 14.dp, color: Color? = null) {
    val track = Locus.colors.track
    // [color] for a ring that shows progress rather than a level (a checklist): its tone, not caution at 80%.
    @Suppress("NAME_SHADOWING") val color = color ?: fraction?.let { levelColor(it) } ?: track
    val sweep by animateFloatAsState((fraction ?: 0f) * 360f, Motion.slow(), label = "ring")
    androidx.compose.foundation.Canvas(modifier.size(size)) {
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(width = this.size.minDimension * 0.18f, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        val inset = stroke.width / 2
        val arcSize = androidx.compose.ui.geometry.Size(this.size.width - stroke.width, this.size.height - stroke.width)
        drawArc(track, 0f, 360f, false, topLeft = Offset(inset, inset), size = arcSize, style = stroke)
        if (sweep > 0f) drawArc(color, -90f, sweep, false, topLeft = Offset(inset, inset), size = arcSize, style = stroke)
    }
}

/**
 * A copy button's confirmation: [shown] for two seconds after [copied]. Android 13+ confirms
 * clipboard writes itself, so there it never shows and the button keeps its copy icon.
 */
@androidx.compose.runtime.Stable
class CopyFeedback internal constructor() {
    var shown by androidx.compose.runtime.mutableStateOf(false)
        internal set

    /** Call after writing to the clipboard. */
    fun copied() {
        if (android.os.Build.VERSION.SDK_INT <= android.os.Build.VERSION_CODES.S_V2) shown = true
    }
}

@Composable
fun rememberCopyFeedback(): CopyFeedback {
    val feedback = remember { CopyFeedback() }
    if (feedback.shown) LaunchedEffect(Unit) { delay(2_000); feedback.shown = false }
    return feedback
}

/** Banner text longer than this (about two lines at 360dp) puts its actions under it. */
private const val BANNER_SIDE_ACTION_CHARS = 90

/** The most of a row a trailing chip, value or button may take, so the title always keeps the rest. */
internal const val TRAILING_SHARE = 0.42f

/**
 * Measures this at no more than [share] of the width it's offered, so a trailing piece of a row can't
 * squeeze the title beside it to nothing at a large font. The piece wraps or ellipsizes inside instead.
 */
fun Modifier.atMostShare(share: Float): Modifier = layout { measurable, constraints ->
    val max = if (constraints.hasBoundedWidth) (constraints.maxWidth * share).toInt() else constraints.maxWidth
    val placeable = measurable.measure(constraints.copy(minWidth = 0, maxWidth = max.coerceAtLeast(constraints.minWidth.coerceAtMost(max))))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/**
 * [main] with [side] at its end, vertically centred, while [main] keeps at least [mainShare] of the
 * width; otherwise [side] goes under [main], at the start. For a title with an action, a message with a
 * button: at a large font or with a long label nothing is squeezed into a narrow column.
 */
@Composable
fun SideOrBelow(
    modifier: Modifier = Modifier,
    gap: Dp = Spacing.sm,
    mainShare: Float = 0.6f,
    main: @Composable () -> Unit,
    side: @Composable () -> Unit,
) {
    androidx.compose.ui.layout.Layout(
        contents = listOf(main, side),
        modifier = modifier,
    ) { (mainMeasurables, sideMeasurables), constraints ->
        val width = constraints.maxWidth
        val gapPx = gap.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val sideWidth = sideMeasurables.maxOfOrNull { it.maxIntrinsicWidth(constraints.maxHeight) } ?: 0
        val beside = sideWidth == 0 || !constraints.hasBoundedWidth || width - sideWidth - gapPx >= width * mainShare
        if (beside) {
            val sides = sideMeasurables.map { it.measure(loose) }
            val sw = sides.maxOfOrNull { it.width } ?: 0
            val mainMax = if (sw == 0) width else (width - sw - gapPx).coerceAtLeast(0)
            val mains = mainMeasurables.map { it.measure(loose.copy(maxWidth = mainMax)) }
            val h = maxOf(mains.maxOfOrNull { it.height } ?: 0, sides.maxOfOrNull { it.height } ?: 0)
            layout(width, h) {
                mains.forEach { it.placeRelative(0, (h - it.height) / 2) }
                sides.forEach { it.placeRelative(width - it.width, (h - it.height) / 2) }
            }
        } else {
            val mains = mainMeasurables.map { it.measure(loose) }
            val sides = sideMeasurables.map { it.measure(loose) }
            val mh = mains.maxOfOrNull { it.height } ?: 0
            val sh = sides.maxOfOrNull { it.height } ?: 0
            layout(width, mh + gapPx + sh) {
                mains.forEach { it.placeRelative(0, 0) }
                sides.forEach { it.placeRelative(0, mh + gapPx) }
            }
        }
    }
}
