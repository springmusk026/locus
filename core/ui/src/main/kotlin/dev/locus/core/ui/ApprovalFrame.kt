package dev.locus.core.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.ChoiceRow
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.onContainer
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Whether everything a card asks has been in view: a yes counts only then (docs/design/approvals-waiting.md, "What the card
 * says"). Kept by [rememberAskedInView], filled by [ApprovalFrame].
 */
@Stable
class AskedInView internal constructor(private val scope: CoroutineScope, pinned: Boolean) {
    internal val scroll = ScrollState(0)
    internal var height by mutableIntStateOf(0)

    /** The end of what is asked has been on screen; stays true once it has. */
    internal var read by mutableStateOf(false)

    /** The answers stand under every word, so whoever reaches them went past it all. */
    internal var above by mutableStateOf(!pinned)

    /** Little height, as over an open keyboard, or a large font: Details then follows what is asked, so the answers leave that the room. */
    var low by mutableStateOf(false)
        internal set

    val whole: Boolean get() = above || read

    /** Over the choice and over the buttons. */
    internal val gap: Dp get() = if (low) Spacing.sm else Spacing.lg
    internal val laidOut: Boolean get() = height > 0 && scroll.viewportSize > 0
    internal val atEnd: Boolean get() = laidOut && scroll.value + scroll.viewportSize >= height

    /** The next part of what is asked. */
    fun showMore() {
        scope.launch { scroll.animateScrollBy(scroll.viewportSize * PAGE) }
    }

    private companion object {
        /** A page keeps its last lines in view, so nobody loses their place. */
        const val PAGE = 0.8f
    }
}

/** The state of the request named [id]: another one starts at its first line, unseen. [pinned] as [ApprovalFrame]'s. */
@Composable
fun rememberAskedInView(id: Any, pinned: Boolean): AskedInView {
    val scope = rememberCoroutineScope()
    val inView = remember(id, pinned) { AskedInView(scope, pinned) }
    LaunchedEffect(inView) {
        if (!pinned) return@LaunchedEffect
        snapshotFlow { inView.laidOut }.first { it }
        // The card takes its form for the height in its first frames: only then is it known whether there's more to scroll to.
        repeat(FORM_FRAMES) { withFrameNanos {} }
        val scrolled = !inView.atEnd
        snapshotFlow { inView.atEnd }.first { it }
        // The button that scrolled here becomes Allow: not under a finger that is still tapping.
        if (scrolled) delay(SETTLE)
        inView.read = true
    }
    return inView
}

/**
 * The surface of every request (Locus's own approval, a coding agent's, voice mode's): [asked], [details] once they are
 * open, then the [answers].
 *
 * [pinned] is for a place of limited height (the chat's dock, the browser's): what is asked and Details scroll, each in its
 * own part, and the answers stay in view under them, with the keyboard open too. A yes to words nobody has seen is not
 * possible there: until the end of [asked] has been in view, [AskedInView.whole] is false and the answers offer to show the
 * rest instead. Where there is no height for the [choice] too (a phone on its side, a large font over a keyboard), it stands
 * under what is asked and scrolls with it; where not even the [answers] leave a line of what they answer, the card scrolls as
 * one, the answers last.
 */
@Composable
fun ApprovalFrame(
    inView: AskedInView,
    asked: @Composable ColumnScope.() -> Unit,
    modifier: Modifier = Modifier,
    tone: Tone = Tone.Caution,
    pinned: Boolean = false,
    index: Int = 0,
    count: Int = 1,
    /** Opens and closes Details; null where everything is said already. */
    toggle: DetailsToggle? = null,
    /** Beside Details: Dismiss. */
    footer: (@Composable () -> Unit)? = null,
    details: (@Composable ColumnScope.() -> Unit)? = null,
    /** How long to allow it ([AllowFor]). Its state is the caller's: it changes place with the height. */
    choice: (@Composable () -> Unit)? = null,
    answers: @Composable ColumnScope.() -> Unit,
) {
    val parts = FrameParts(asked, toggle, footer, details, choice, answers)
    if (pinned) {
        PinnedFrame(inView, parts, tone, index, count, modifier)
    } else {
        val large = largeFont()
        StateSurface(tone, modifier, index, count, quietEnd = parts.quietEnd(above = large)) {
            parts.asked(this)
            if (large) toggle?.Above()
            parts.details?.invoke(this)
            parts.choice?.invoke()
            Answers(parts, above = large)
        }
    }
}

/** What stands on a request's card, from the top. */
private class FrameParts(
    val asked: @Composable ColumnScope.() -> Unit,
    val toggle: DetailsToggle?,
    val footer: (@Composable () -> Unit)?,
    val details: (@Composable ColumnScope.() -> Unit)?,
    val choice: (@Composable () -> Unit)?,
    val answers: @Composable ColumnScope.() -> Unit,
) {
    /** The card ends in a text button, whose own height is room enough under it. Details stands [above] the answers or under them. */
    fun quietEnd(above: Boolean): Boolean = footer != null || (toggle != null && !above)
}

/** The answers, and the text buttons under them. */
@Composable
private fun ColumnScope.Answers(parts: FrameParts, above: Boolean) {
    parts.answers(this)
    if (!parts.quietEnd(above)) return
    FlowRow(Modifier.fillMaxWidth().padding(top = Spacing.xs), horizontalArrangement = Arrangement.Center) {
        if (!above) parts.toggle?.Under()
        parts.footer?.invoke()
    }
}

/** The card where the height is limited: how its parts share it is [ApprovalFrame]'s to say. */
@Composable
private fun PinnedFrame(inView: AskedInView, parts: FrameParts, tone: Tone, index: Int, count: Int, modifier: Modifier = Modifier) = BoxWithConstraints(modifier) {
    val low = largeFont() || with(LocalDensity.current) { constraints.maxHeight < LowHeight.roundToPx() }
    // Before the parts below read it, so they have their form from the first frame.
    inView.low = low
    var answersHeight by remember(inView, low) { mutableIntStateOf(0) }
    var choiceHeight by remember(inView) { mutableIntStateOf(0) }
    val room = with(LocalDensity.current) { constraints.maxHeight - answersHeight - AskedMin.roundToPx() }
    val tight = room < 0
    val choiceScrolls = room < choiceHeight
    SideEffect { inView.above = tight }
    val choicePart = @Composable { parts.choice?.let { Column(Modifier.fillMaxWidth().onSizeChanged { size -> choiceHeight = size.height }) { it() } } }
    Column(Modifier.scrollsIf(tight, rememberScrollState())) {
        StateSurface(tone, index = index, count = count, quietEnd = parts.quietEnd(above = low)) {
            AskedOverDetails(
                asked = {
                    Column(Modifier.scrollsIf(!tight, inView.scroll)) {
                        Column(Modifier.fillMaxWidth().onSizeChanged { inView.height = it.height }, content = parts.asked)
                        // No height for two parts: Details follow in the same one.
                        if (low) {
                            parts.toggle?.Above()
                            parts.details?.invoke(this)
                        }
                        if (choiceScrolls) choicePart()
                    }
                },
                details = parts.details?.takeIf { !low }?.let { more ->
                    { Column(Modifier.fillMaxWidth().scrollsIf(!tight, rememberScrollState()), content = more) }
                },
                modifier = if (tight) Modifier else Modifier.weight(1f, fill = false),
            )
            if (!choiceScrolls) choicePart()
            key(low) {
                // Scrolling as one, the button's words are others and may be shorter: what decides stays the height it had before, so it can't flicker.
                Column(Modifier.fillMaxWidth().onSizeChanged { if (!inView.above) answersHeight = it.height }) { Answers(parts, above = low) }
            }
        }
    }
}

private fun Modifier.scrollsIf(scrolls: Boolean, state: ScrollState): Modifier = if (scrolls) verticalScroll(state) else this

/** The button that opens and closes a card's Details. */
class DetailsToggle(private val open: Boolean, private val onToggle: () -> Unit) {
    /** Under what is asked, on its edge. */
    @Composable
    internal fun Above() = Button(PaddingValues(end = Spacing.sm))

    @Composable
    internal fun Under() = Button(PaddingValues(horizontal = Spacing.sm))

    @Composable
    private fun Button(room: PaddingValues) = TextButton(onClick = onToggle, contentPadding = room) {
        Text(stringResource(if (open) R.string.ui_approval_hide_details else R.string.ui_approval_details))
    }
}

/** [details] get what [asked] leaves, and at least a third of a limited height; both are only as tall as they need. */
@Composable
private fun AskedOverDetails(asked: @Composable () -> Unit, details: (@Composable () -> Unit)?, modifier: Modifier = Modifier) {
    Layout(contents = listOf(asked, details ?: {}), modifier = modifier) { (askedPart, detailsPart), constraints ->
        val loose = constraints.copy(minHeight = 0)
        val more = detailsPart.firstOrNull()
        val limited = constraints.hasBoundedHeight
        val first = askedPart.first().measure(if (more == null || !limited) loose else loose.copy(maxHeight = loose.maxHeight - loose.maxHeight / DETAILS_PART))
        val second = more?.measure(if (limited) loose.copy(maxHeight = loose.maxHeight - first.height) else loose)
        layout(first.width, first.height + (second?.height ?: 0)) {
            first.placeRelative(0, 0)
            second?.placeRelative(0, first.height)
        }
    }
}

/**
 * How long to allow it: [line] says what the chosen one allows, [reach] where a wider one counts. The choices themselves are
 * short ([choices]).
 */
@Composable
fun AllowFor(asked: AskedInView, line: AnnotatedString, reach: String?, choices: List<String>, chosen: Int, onChoose: (Int) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(top = asked.gap)) {
        Text(line, style = LocusType.label, color = Tone.Caution.onContainer())
        reach?.let { SupportingText(it, style = LocusType.rowSupporting) }
        ChoiceRow(stringResource(R.string.ui_approval_allow_for), choices, chosen, onChoose, Modifier.padding(top = Spacing.sm), tone = Tone.Caution)
    }
}

/** Deny and Allow side by side at every size, so neither is ever out of sight. Until all of what is asked was in view, [allow] shows the rest of it instead. */
@Composable
fun ApprovalButtons(asked: AskedInView, deny: ButtonSpec, allow: ButtonSpec, modifier: Modifier = Modifier) = JoinedButtons(
    quiet = deny,
    main = if (asked.whole) allow else ButtonSpec(stringResource(R.string.ui_approval_show_rest), asked::showMore),
    modifier = modifier.padding(top = asked.gap),
    mainWeight = if (largeFont()) 1f else ALLOW_WEIGHT,
    stack = false,
)

/** Allow against Deny: the wider one, with room for "Always allow". */
private const val ALLOW_WEIGHT = 1.6f
private const val DETAILS_PART = 3
private const val FORM_FRAMES = 3
private val SETTLE = 500.milliseconds

/** What a title, a command, the choice, the answers and Details need. */
private val LowHeight = Sizes.touchTarget * 8

/** The card's own edges, a title and a line of what is asked. */
private val AskedMin = Sizes.touchTarget + Spacing.xxl
