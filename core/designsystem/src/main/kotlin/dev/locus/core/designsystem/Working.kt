package dev.locus.core.designsystem

import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.drawscope.scale
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp

// "Locus is working": one horizontal motion, left to right (docs/design/design-system.md, "Working").
// The mark is the app icon's core travelling along a thin track: it crosses it with a sharp
// leading edge and a soft tail, and the same light crosses the label after it. It loops only while the
// work runs (the caller shows it only then) and stands still with "Remove animations" and in renders.

// The working indicator's sizes. The compact mark takes the place a state dot had in a dense row.
private val MarkSize = DpSize(20.dp, 8.dp)
private val CompactMarkSize = DpSize(14.dp, 6.dp)

/** The light's width on a label: a word or two, so it reads as passing, not as a highlight. */
private val ShimmerBand = 56.dp

/** Where the core rests when nothing moves, as a share of the track: past the middle, heading right. */
private const val STILL_HEAD = 0.62f

/** How long the core's tail is, as a share of the track. */
private const val TAIL = 0.55f

/** The track's thickness, as a share of the core's diameter. */
private const val LINE = 0.3f

/**
 * True when motion should stop: the system's "Remove animations" (animator duration scale 0), or a
 * preview or screenshot render, which shows the still frame. Follows the setting while on screen.
 */
@Composable
fun rememberReduceMotion(): Boolean {
    if (LocalInspectionMode.current) return true
    val resolver = LocalContext.current.contentResolver
    var off by remember(resolver) { mutableStateOf(animationsOff(resolver)) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                off = animationsOff(resolver)
            }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return off
}

/** "Remove animations", or an animator speed of 0, as it is now. */
internal fun animationsOff(resolver: android.content.ContentResolver): Boolean =
    Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

/** The animation's name in the inspector; not shown to anyone. */
private const val WORKING_ANIMATION = "working"

/**
 * The sweep's progress, 0 to 1 and round again, read where it's drawn so a frame redraws without
 * recomposing; null when motion is off, for the still frame.
 */
@Composable
internal fun rememberWorkingPhase(): (() -> Float)? {
    // Still: no transition at all, so nothing asks for frames.
    if (rememberReduceMotion()) return null
    val sweep = rememberInfiniteTransition(WORKING_ANIMATION).animateFloat(0f, 1f, Motion.sweep(), WORKING_ANIMATION)
    return remember(sweep) { { sweep.value } }
}

/**
 * Locus's working mark: the app icon's core, in the accent, crossing a thin track from start to end.
 * Show it only while the work runs. Decorative: the text beside it, or [modifier]'s semantics, say
 * what is running. [compact] fits a dense row where a state dot was (a checklist item, a tool call).
 */
@Composable
fun WorkingMark(modifier: Modifier = Modifier, compact: Boolean = false) {
    WorkingMark(rememberWorkingPhase(), modifier, compact)
}

@Composable
internal fun WorkingMark(phase: (() -> Float)?, modifier: Modifier = Modifier, compact: Boolean = false) {
    val accent = MaterialTheme.colorScheme.primary
    Spacer(
        modifier
            .size(if (compact) CompactMarkSize else MarkSize)
            .mirroredInRtl()
            .drawWithCache {
                val r = size.height / 2
                // Everything the core and its tail cover, so they enter and leave through rounded ends.
                val bounds = Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(r))) }
                // The line the core travels along: thin, so the still mark never reads as a switch.
                val line = size.height * LINE
                val tail = size.width * TAIL
                // The core enters from the left edge and leaves with its tail, so the loop has no jump.
                val travel = size.width + tail + 2 * r
                onDrawBehind {
                    drawRoundRect(
                        accent.copy(alpha = Emphasis.toneOutline),
                        topLeft = Offset(0f, r - line / 2),
                        size = Size(size.width, line),
                        cornerRadius = CornerRadius(line / 2),
                    )
                    val head = phase?.let { -r + it() * travel } ?: (size.width * STILL_HEAD)
                    clipPath(bounds) {
                        drawRect(
                            Brush.horizontalGradient(0f to Color.Transparent, 1f to accent.copy(alpha = Emphasis.muted), startX = head - tail, endX = head),
                            topLeft = Offset(head - tail, r - line),
                            size = Size(tail, 2 * line),
                        )
                        drawCircle(accent, radius = r, center = Offset(head, r))
                    }
                }
            },
    )
}

/** Draws what follows mirrored in a right-to-left layout, for a drawing that travels from start to end. */
private fun Modifier.mirroredInRtl(): Modifier = drawWithContent {
    scale(if (layoutDirection == LayoutDirection.Rtl) -1f else 1f, 1f) { this@drawWithContent.drawContent() }
}

/**
 * A label that something is working on ("Thinking…", "Running tests"): muted text with a light passing
 * over it from start to end, in step with [WorkingMark]. Still, it is plain muted text. TalkBack reads the
 * text as any [Text]; the light is drawing only.
 */
@Composable
fun ShimmerText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.labelLarge,
    maxLines: Int = 1,
) {
    ShimmerText(text, rememberWorkingPhase(), modifier, style, maxLines)
}

@Composable
internal fun ShimmerText(
    text: String,
    phase: (() -> Float)?,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.labelLarge,
    maxLines: Int = 1,
) {
    val glint = MaterialTheme.colorScheme.onSurface
    val light = if (phase == null) {
        Modifier
    } else {
        // Offscreen, so the light lands only on the glyphs (SrcAtop) and the background stays as it is.
        Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
            drawContent()
            val band = ShimmerBand.toPx()
            val head = phase() * (size.width + band)
            // Mirrored, the light crosses a right-to-left line the way it is read.
            scale(if (layoutDirection == LayoutDirection.Rtl) -1f else 1f, 1f) {
                drawRect(
                    // A soft tail behind a sharp leading edge, as the mark's core.
                    Brush.horizontalGradient(0f to Color.Transparent, 0.8f to glint, 1f to Color.Transparent, startX = head - band, endX = head),
                    blendMode = BlendMode.SrcAtop,
                )
            }
        }
    }
    Text(
        text,
        modifier.then(light),
        style = style.directedBy(text),
        // The muted text colour reaches 4.5:1 on the background on its own; the light only brightens it.
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * "What Locus is doing right now", while it does it: the [WorkingMark] and the [ShimmerText] in one
 * line. Replaces a [StatusLine] in [Tone.Live] wherever live means work in progress; a service that is
 * merely up keeps its [StatusDot]. [maxLines] 2 where the sentence may wrap (a card, a large font).
 */
@Composable
fun WorkingStatusLine(text: String, modifier: Modifier = Modifier, maxLines: Int = 1, style: TextStyle = MaterialTheme.typography.labelLarge) {
    WorkingStatusLine(text, rememberWorkingPhase(), modifier, maxLines, style)
}

@Composable
internal fun WorkingStatusLine(
    text: String,
    phase: (() -> Float)?,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
    style: TextStyle = MaterialTheme.typography.labelLarge,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        WorkingMark(phase)
        ShimmerText(text, phase, Modifier.padding(start = Spacing.sm), style, maxLines)
    }
}
