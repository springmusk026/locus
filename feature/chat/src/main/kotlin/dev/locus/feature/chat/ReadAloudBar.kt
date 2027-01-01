package dev.locus.feature.chat

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Stroke
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.shownChatTitle
import dev.locus.core.model.VoiceSettings
import dev.locus.core.ui.LocalAnswerDictation
import dev.locus.core.ui.largeFont

/** What the reading bar shows. */
@Immutable
internal data class ReadAloudBarState(
    /** Null: a locked chat, which is never named. */
    val title: String?,
    val paused: Boolean = false,
    /** The paragraph being read, from 1, and how many there are; 0 while the reply is being prepared. */
    val paragraph: Int = 0,
    val paragraphs: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val speed: Float = 1f,
)

internal class ReadAloudBarActions(
    val playOrPause: () -> Unit = {},
    val back: () -> Unit = {},
    val forward: () -> Unit = {},
    val speed: (Float) -> Unit = {},
    val close: () -> Unit = {},
    val openChat: () -> Unit = {},
)

/**
 * The app's screens ([content]) with the app's one reader for them, and its bar on top while a reply is read aloud
 * (docs/design/voice-mode.md, "Read aloud"). [onOpenChat] opens the chat the reply is from.
 */
@Composable
fun ReadAloudHost(onOpenChat: (String) -> Unit, viewModel: ReadAloudViewModel = hiltViewModel(), content: @Composable () -> Unit) {
    val reader = viewModel.reader
    val activity = LocalActivity.current
    // Turning the phone isn't leaving.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { if (activity?.isChangingConfigurations != true) reader.onScreen = false }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { reader.onScreen = true }
    val feedback by rememberUpdatedState(Locus.feedback)
    LaunchedEffect(viewModel) { viewModel.messages.collect { (text, tone) -> feedback.front.show(text, tone) } }
    val open by rememberUpdatedState(onOpenChat)
    val actions = remember(viewModel) {
        ReadAloudBarActions(
            playOrPause = { if (reader.paused) reader.resume() else reader.pause() },
            back = { reader.place.back?.let(reader::skipTo) },
            forward = { reader.place.forward?.let(reader::skipTo) },
            speed = viewModel::setSpeed,
            close = reader::stop,
            openChat = { reader.reading?.let { open(it.chatId) } },
        )
    }
    val dictation = remember(viewModel) { CardDictation { viewModel.voice.value } }
    CompositionLocalProvider(LocalReadAloud provides reader, LocalAnswerDictation provides dictation) {
        ReadAloudFrame(barState(viewModel), actions, content)
    }
}

@Composable
private fun barState(viewModel: ReadAloudViewModel): ReadAloudBarState? {
    val reader = viewModel.reader
    val chat by viewModel.chat.collectAsStateWithLifecycle()
    val voice by viewModel.voice.collectAsStateWithLifecycle()
    val reading = reader.reading ?: return null
    val place = reader.place
    return ReadAloudBarState(
        // Until the title of this very chat is known, it isn't named.
        title = chat?.takeIf { it.chatId == reading.chatId }?.title,
        paused = reader.paused,
        paragraph = place.text?.takeUnless { it.isEmpty }?.let { it.paragraphOf(place.sentence) + 1 } ?: 0,
        paragraphs = place.text?.paragraphs ?: 0,
        canGoBack = place.back != null,
        canGoForward = place.forward != null,
        speed = voice.rate,
    )
}

/**
 * [content] under the reading bar. The bar takes its own room at the top, under the status bar, and the screen below it
 * starts where it ends: so it never lies over a screen, and stays away from the bottom, where the composer, the
 * keyboard and the waiting banner are. Where the keyboard leaves only a few lines ([keyboardLeavesRoom]) the bar makes way
 * for them: the reading goes on, and the bar is back with the keyboard gone.
 */
@Composable
internal fun ReadAloudFrame(state: ReadAloudBarState?, actions: ReadAloudBarActions, content: @Composable () -> Unit) {
    val shown = remember { MutableTransitionState(state != null) }
    shown.targetState = state != null && keyboardLeavesRoom()
    // The last one stays while the bar leaves, so it doesn't go blank on the way.
    val last = remember { arrayOf(state) }
    if (state != null) last[0] = state
    val top = WindowInsets.safeDrawing.only(WindowInsetsSides.Top)
    val barThere = shown.currentState || shown.targetState
    Surface(color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize()) {
            Column(if (barThere) Modifier.windowInsetsPadding(top) else Modifier) {
                AnimatedVisibility(shown, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                    last[0]?.let { ReadAloudBar(it, actions) }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth().then(if (barThere) Modifier.consumeWindowInsets(top) else Modifier)) { content() }
        }
    }
}

/** Over an open keyboard, the window still has the height for the bar, a chat's header, its message box and some of the chat. */
@Composable
private fun keyboardLeavesRoom(): Boolean {
    val density = LocalDensity.current
    val window = LocalWindowInfo.current
    val ime = WindowInsets.ime
    val leaves by remember(density, window, ime) {
        derivedStateOf { ime.getBottom(density).let { it == 0 || window.containerSize.height - it >= with(density) { LeastRoom.roundToPx() } } }
    }
    return leaves
}

/** The height the bar asks for over a keyboard: a window 800dp high has it, one of 640dp doesn't. */
private val LeastRoom = Sizes.touchTarget * 9

/**
 * What is read, back and forward by paragraph, pause, speed and close, in one row. On a narrow screen or at a large font
 * the title takes a row of its own, which gives way while the keyboard is open.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReadAloudBar(state: ReadAloudBarState, actions: ReadAloudBarActions, keyboard: Boolean = WindowInsets.isImeVisible) {
    Column(Modifier.fillMaxWidth().semantics { isTraversalGroup = true }, horizontalAlignment = Alignment.CenterHorizontally) {
        BoxWithConstraints(
            Modifier.widthIn(max = Sizes.contentMax).fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
        ) {
            val stacked = largeFont() || maxWidth < ONE_ROW
            Column(Modifier.padding(start = Spacing.lg, end = Spacing.xs)) {
                if (stacked && !keyboard) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ReadingTitle(state, actions.openChat, Modifier.weight(1f))
                        CloseButton(actions.close)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!stacked) ReadingTitle(state, actions.openChat, Modifier.weight(1f))
                    PlayerButtons(state, actions)
                    if (stacked) Spacer(Modifier.weight(1f))
                    SpeedButton(state.speed, actions.speed)
                    if (!stacked || keyboard) CloseButton(actions.close)
                }
            }
        }
        HorizontalDivider(thickness = Stroke.hairline, color = Locus.colors.hairline)
    }
}

/** The narrowest bar with room for a few words of the title beside the buttons. */
private val ONE_ROW = 360.dp // design-exception: the width where the bar's layout changes, not a size

/** The chat's title over how far the reading is; a tap opens the chat. */
@Composable
private fun ReadingTitle(state: ReadAloudBarState, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val title = when {
        state.title == null -> stringResource(R.string.chat_waiting_locked)
        state.title.isBlank() -> stringResource(R.string.chat_waiting_untitled)
        else -> shownChatTitle(state.title)
    }
    val paused = stringResource(R.string.chat_readaloud_paused).takeIf { state.paused }
    val reading = stringResource(R.string.chat_readaloud_reading)
    val part = if (state.paragraph > 0) stringResource(R.string.chat_readaloud_part, state.paragraph, state.paragraphs) else null
    val partSpoken = if (state.paragraph > 0) stringResource(R.string.chat_readaloud_part_spoken, state.paragraph, state.paragraphs) else null
    // The position is in the name, not the state: TalkBack says a changed state at once, over every paragraph read.
    val spoken = listOfNotNull(stringResource(R.string.chat_readaloud_player, title), partSpoken).joinToString(", ")
    Column(
        modifier.heightIn(min = Sizes.touchTarget)
            .clickable(onClickLabel = stringResource(R.string.chat_readaloud_open_chat), role = Role.Button, onClick = onOpen)
            .semantics(mergeDescendants = true) {
                contentDescription = spoken
                stateDescription = paused ?: reading
            },
        verticalArrangement = Arrangement.Center,
    ) {
        Column(Modifier.clearAndSetSemantics {}) {
            Text(title, style = LocusType.cardTitle.copy(textDirection = TextDirection.Content), maxLines = 1, overflow = TextOverflow.Ellipsis)
            SupportingText(paused ?: part ?: reading, maxLines = 1)
        }
    }
}

/** Back, play or pause, forward: left to right in every language, as on any player. */
@Composable
private fun PlayerButtons(state: ReadAloudBarState, actions: ReadAloudBarActions) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row {
            BarButton(LocusIcons.PreviousPart, stringResource(R.string.chat_readaloud_back), actions.back, enabled = state.canGoBack)
            if (state.paused) {
                BarButton(LocusIcons.Play, stringResource(R.string.chat_readaloud_resume), actions.playOrPause)
            } else {
                BarButton(LocusIcons.Pause, stringResource(R.string.chat_readaloud_pause), actions.playOrPause)
            }
            BarButton(LocusIcons.NextPart, stringResource(R.string.chat_readaloud_forward), actions.forward, enabled = state.canGoForward)
        }
    }
}

@Composable
private fun CloseButton(onClose: () -> Unit) = BarButton(LocusIcons.Close, stringResource(R.string.chat_readaloud_close), onClose)

@Composable
private fun BarButton(icon: ImageVector, label: String, onClick: () -> Unit, enabled: Boolean = true) {
    IconButton(onClick = onClick, enabled = enabled) { Icon(icon, contentDescription = label) }
}

/** The speed, and the choices Settings → Voice has. */
@Composable
private fun SpeedButton(speed: Float, onPick: (Float) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val spoken = stringResource(R.string.chat_readaloud_speed, VoiceSettings.rateLabel(speed))
    Box {
        TextButton(onClick = { open = true }) {
            Text(VoiceSettings.rateLabel(speed), Modifier.semantics { contentDescription = spoken }, maxLines = 1)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            VoiceSettings.RATES.forEach { choice ->
                val chosen = VoiceSettings.rateLabel(choice) == VoiceSettings.rateLabel(speed)
                DropdownMenuItem(
                    text = { Text(VoiceSettings.rateLabel(choice)) },
                    onClick = {
                        open = false
                        onPick(choice)
                    },
                    modifier = Modifier.semantics { selected = chosen },
                    trailingIcon = if (chosen) ({ Icon(LocusIcons.Check, contentDescription = null) }) else null,
                )
            }
        }
    }
}
