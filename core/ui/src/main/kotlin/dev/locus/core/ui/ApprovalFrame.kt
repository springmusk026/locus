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
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.ChoiceRow
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Whether everything a card asks has been in view: a yes counts only then (docs/design/approvals-waiting.md, "What the card
 * says"). Kept by [rememberAskedInView], filled by [ApprovalFrame].
 */
@Stable
class AskedInView internal constructor(private val scope: CoroutineScope, pinned: Boolean, val still: StillCard, private val hideKeyboard: () -> Unit) {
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

    /** The line that says what the chosen answer allows ([AllowFor]). */
    internal val line = AllowedLine()

    /** The height the line and the answers have to be in view together, and where the answers end in the window. */
    internal var room by mutableIntStateOf(0)
    internal var answersEnd by mutableFloatStateOf(0f)

    /**
     * Whether the answer chosen may be given: all that is asked has been in view, and for a [wider] yes the line that says what
     * it allows still is. Where they are further apart than there is [room] for, having read the line on the way is enough.
     */
    fun mayAnswer(wider: Boolean): Boolean = whole && (!wider || line.shown || (above && line.whole && answersEnd - line.bottom >= room))

    /** [mayAnswer] is told by the button's words; the wait for the card to stand still isn't. */
    fun answer(wider: Boolean = false, send: () -> Unit) {
        if (mayAnswer(wider)) still.answer(send)
    }

    /** Over the choice and over the buttons. */
    internal val gap: Dp get() = if (low) Spacing.sm else Spacing.lg
    internal val laidOut: Boolean get() = height > 0 && scroll.viewportSize > 0
    internal val atEnd: Boolean get() = laidOut && scroll.value + scroll.viewportSize >= height

    /** The next part of what is asked. */
    private fun showMore() {
        scope.launch { scroll.animateScrollBy(scroll.viewportSize * PAGE) }
    }

    /**
     * What is missing before the answer may be given ([mayAnswer]), for the button and TalkBack's action alike. It also puts
     * the keyboard away: over it a small phone has room for two or three lines at a time.
     */
    fun showRest() {
        hideKeyboard()
        if (whole) showLine() else showMore()
    }

    /** The line's first part nobody has seen, else its end. */
    internal fun showLine() {
        scope.launch { line.bringIntoView((if (above) room else scroll.viewportSize) * PAGE) }
    }

    /** Where [text], the line of a [wider] answer or of the plain one, is drawn. */
    internal fun linePlaced(text: AnnotatedString, wider: Boolean, at: LayoutCoordinates) {
        val before = line.shown
        line.placed(text, at)
        // The button that brought it here becomes the answer: not under a finger that is still tapping.
        if (wider && line.shown && !before) still.restart()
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
    val still = rememberStillCard(id)
    val keyboard by rememberUpdatedState(LocalSoftwareKeyboardController.current)
    val inView = remember(still, pinned) { AskedInView(scope, pinned, still, hideKeyboard = { keyboard?.hide() }) }
    LaunchedEffect(inView) {
        if (!pinned) return@LaunchedEffect
        snapshotFlow { inView.laidOut }.first { it }
        // The card takes its form for the height in its first frames: only then is it known whether there's more to scroll to.
        repeat(FORM_FRAMES) { withFrameNanos {} }
        val scrolled = !inView.atEnd
        snapshotFlow { inView.atEnd }.first { it }
        // The button that scrolled here becomes Allow: not under a finger that is still tapping.
        if (scrolled) delay(STILL_FOR)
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
        // What the page it scrolls in has for sure, beside bars, a message box and a keyboard.
        inView.room = LocalWindowInfo.current.containerSize.height / PAGE_PART
        StateSurface(tone, modifier.standsStill(inView.still), index, count, quietEnd = parts.quietEnd(above = large)) {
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
private fun PinnedFrame(inView: AskedInView, parts: FrameParts, tone: Tone, index: Int, count: Int, modifier: Modifier = Modifier) = BoxWithConstraints(modifier.standsStill(inView.still)) {
    val low = largeFont() || with(LocalDensity.current) { constraints.maxHeight < LowHeight.roundToPx() }
    // Before the parts below read it, so they have their form from the first frame.
    inView.low = low
    inView.room = constraints.maxHeight
    var answersHeight by remember(inView, low) { mutableIntStateOf(0) }
    val place = remember(inView) { ChoicePlace() }
    val room = with(LocalDensity.current) { constraints.maxHeight - answersHeight - AskedMin.roundToPx() }
    val tight = room < 0
    val choiceScrolls = room < place.height
    SideEffect { inView.above = tight }
    val choice by rememberUpdatedState(parts.choice)
    // One and the same in both places: the choices opened at a large font stay open when their height moves them.
    val choicePart = remember(inView) {
        movableContentOf {
            choice?.let { Column(Modifier.fillMaxWidth().onPlaced { place.top = it.positionInParent().y.roundToInt() }.onSizeChanged { place.resized(it.height, inView.line.text) }) { it() } }
        }
    }
    LaunchedEffect(choiceScrolls, place.height) { if (choiceScrolls) place.follow(inView) }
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

/** Where the choice stands in [PinnedFrame]'s card, and how the card follows it when it's opened. */
@Stable
private class ChoicePlace {
    var height by mutableIntStateOf(0)
        private set
    var top = 0

    /** Its height before it was opened; 0 while it wasn't. */
    private var closed = 0
    private var said: AnnotatedString? = null

    fun resized(to: Int, line: AnnotatedString?) {
        closed = if (to > height) height else 0
        said = line
        height = to
    }

    /** The user opened it: the card scrolls, so the choices aren't out of sight. If they don't all fit, from the first one down. */
    suspend fun follow(inView: AskedInView) {
        val header = closed
        withFrameNanos {}
        // Another line: it grew because one was chosen, and [AllowFor] shows what that allows.
        if (header == 0 || inView.line.text != said) return
        inView.scroll.animateScrollTo((top + height - inView.scroll.viewportSize).coerceIn(top, top + header))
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
    val wider = chosen > 0
    LaunchedEffect(line, wider) {
        if (!wider) return@LaunchedEffect
        withFrameNanos {}
        asked.showLine()
    }
    Column(modifier.fillMaxWidth().padding(top = asked.gap)) {
        // Its own for each choice: another line starts unseen.
        key(line) {
            Text(
                line,
                Modifier.bringIntoViewRequester(asked.line.requester).onGloballyPositioned { asked.linePlaced(line, wider, it) },
                style = LocusType.label,
                color = Locus.colors.onCautionContainer,
            )
        }
        reach?.let { SupportingText(it, style = LocusType.rowSupporting) }
        ChoiceRow(stringResource(R.string.ui_approval_allow_for), choices, chosen, onChoose, Modifier.padding(top = Spacing.sm), tone = Tone.Caution)
    }
}

/**
 * Deny and Allow side by side at every size, so neither is ever out of sight. Until all of what is asked was in view, and for
 * a [wider] yes the line that says what it allows is, [allow] shows the rest instead.
 *
 * Neither counts before the card stands still ([StillCard]). Deny waits as well: a no to something nobody has read stops the
 * task just the same, and can't be taken back either.
 */
@Composable
fun ApprovalButtons(asked: AskedInView, deny: ButtonSpec, allow: ButtonSpec, modifier: Modifier = Modifier, wider: Boolean = false) {
    val showRest = ButtonSpec(stringResource(R.string.ui_approval_show_rest), onClick = asked::showRest)
    JoinedButtons(
        quiet = deny.copy(onClick = { asked.still.answer(deny.onClick) }),
        main = if (asked.mayAnswer(wider)) allow.copy(onClick = { asked.answer(wider, allow.onClick) }) else showRest,
        modifier = modifier.padding(top = asked.gap).pressedOnceStill(asked.still).onGloballyPositioned { asked.answersEnd = it.positionInWindow().y + it.size.height },
        mainWeight = if (largeFont()) 1f else ALLOW_WEIGHT,
        stack = false,
    )
}

/** Allow against Deny: the wider one, with room for "Always allow". */
private const val ALLOW_WEIGHT = 1.6f
private const val DETAILS_PART = 3
private const val FORM_FRAMES = 3

/** The part of the window a page that scrolls has at least: one of this many. */
private const val PAGE_PART = 2

/** What a title, a command, the choice, the answers and Details need. */
private val LowHeight = Sizes.touchTarget * 8

/** The card's own edges, a title and a line of what is asked. */
private val AskedMin = Sizes.touchTarget + Spacing.xxl
