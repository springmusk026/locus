package dev.locus.feature.chat.voice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.style.TextAlign
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.ui.AnswersLayout
import dev.locus.core.ui.ApprovalBody
import dev.locus.core.ui.DenyButton
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocalAppInFront
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.OrbHold
import dev.locus.core.designsystem.VoiceOrb
import dev.locus.core.designsystem.VoiceSizes
import androidx.compose.ui.platform.LocalDensity
import dev.locus.core.data.speech.VoiceFocus
import dev.locus.core.designsystem.screenContentPadding
import dev.locus.core.model.VoicePause
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.LocalReadAloud
import dev.locus.feature.chat.ChatItem
import dev.locus.feature.chat.ChatUiState
import dev.locus.feature.chat.R
import dev.locus.feature.chat.askedClock
import dev.locus.feature.chat.listeningLanguage
import dev.locus.feature.chat.rememberOwnSpeech

/** What voice mode needs from the chat's state, with voice mode's own words from [words]. Pure, so it's tested. */
internal fun voiceView(state: ChatUiState, words: VoiceWords = VoiceWords()): VoiceAgentView {
    val reply = state.items.lastOrNull { it is ChatItem.Assistant } as ChatItem.Assistant?
    val question = state.pendingQuestion
    return VoiceAgentView(
        running = state.run.running,
        approval = state.pendingApproval,
        question = question?.let { q ->
            var said = q.question.trim()
            q.origin?.let { said = words.fill(words.asks, it.label, said) }
            if (q.options.isNotEmpty()) {
                if (said.lastOrNull() !in SENTENCE_ENDS) said += "."
                val options = if (q.options.size == 1) {
                    q.options.single()
                } else {
                    words.fill(words.listLast, q.options.dropLast(1).reduce { all, next -> words.fill(words.listJoin, all, next) }, q.options.last())
                }
                said = words.fill(words.youCanSay, said, options)
            }
            said
        },
        questionId = question?.key,
        replyKey = reply?.key,
        replyText = reply?.let { r -> r.text.ifBlank { if (dev.locus.core.model.ReplyPictures.anyShown(r.pictures)) words.pictureReply else words.pictureNotShown } },
        activeTool = state.run.activeTool,
        error = state.run.error,
        clockAsked = state.items.lastOrNull { it is ChatItem.ToolCall && it.askedClock }?.key,
    )
}

/** A Locus chat's agent as voice mode talks to it: the composer's send and the approval card's answer. */
internal fun chatVoiceAgent(onSend: (String) -> Unit, onAnswer: (String, Boolean) -> Unit): VoiceAgent = object : VoiceAgent {
    override fun send(text: String) = onSend(text)
    override fun answer(callId: String, approved: Boolean) = onAnswer(callId, approved)
}

/**
 * What a chat that isn't Locus's own (a coding agent's) changes about voice mode: the agent's name in titles and hints,
 * its [rules], its [words], Reconnect, and the [card] (its permission, question or waiting message) and [status] (Stop)
 * shown on the screen. The defaults are a Locus chat's.
 */
@androidx.compose.runtime.Immutable
internal class VoiceExtras(
    val agentName: String? = null,
    val rules: VoiceRules = VoiceRules(),
    /** Voice mode's own words for this chat; null: the app language's ([voiceWords]). */
    val words: VoiceWords? = null,
    val onReconnect: () -> Unit = {},
    val card: (@Composable () -> Unit)? = null,
    /** [card] is a permission or a question: the orb makes room, so its buttons show without scrolling. */
    val asking: Boolean = false,
    val status: (@Composable () -> Unit)? = null,
)

/**
 * Full-screen voice mode over a chat (docs/design/voice-mode.md). It talks to this chat's agent through
 * [agent], the same calls the composer and approval card use, so tools, approvals and caching are the chat's
 * own; [view] is the chat's state as voice mode needs it ([voiceView], or a coding agent's `agentVoiceView`).
 * [blocked] is set when the chat screen needs the user (a send warning, a heat hold). The microphone
 * permission is asked for here, the first time voice mode opens.
 */
@Composable
internal fun VoiceMode(
    view: VoiceAgentView,
    settings: VoiceSettings,
    agent: VoiceAgent,
    blocked: String?,
    onExit: () -> Unit,
    extras: VoiceExtras = VoiceExtras(),
) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) }
    var asked by rememberSaveable { mutableStateOf(false) }
    var denied by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        denied = !ok
    }
    LaunchedEffect(Unit) {
        if (!granted && !asked) {
            asked = true
            permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    BackHandler(onBack = onExit)
    // Back from App info, where the user may have allowed it.
    val owner = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        }
        owner.addObserver(observer)
        onDispose { owner.removeObserver(observer) }
    }

    VoiceSurface {
        if (!granted) {
            MicPermission(denied = denied, onAsk = { permission.launch(Manifest.permission.RECORD_AUDIO) }, onExit = onExit)
        } else {
            VoiceLoop(view, settings, agent, blocked, onExit, extras)
        }
    }
}

/**
 * Voice mode's full-screen layer over the chat. A plain Surface already takes every touch, so the chat
 * underneath can't be tapped through, and it adds no click action: TalkBack reads the status, the
 * transcript and the buttons one by one instead of as one silent screen-sized button. The chat itself is
 * hidden from TalkBack while this is open ([hiddenUnderVoice]).
 */
@Composable
internal fun VoiceSurface(content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, content = content)
}

/** The chat under voice mode: out of TalkBack's reach while [voiceOpen], so swiping can't land on it. */
internal fun Modifier.hiddenUnderVoice(voiceOpen: Boolean): Modifier =
    if (voiceOpen) clearAndSetSemantics {} else this

/** The loop itself, once the microphone is allowed. */
@Composable
private fun VoiceLoop(
    view: VoiceAgentView,
    settings: VoiceSettings,
    agent: VoiceAgent,
    blocked: String?,
    onExit: () -> Unit,
    extras: VoiceExtras,
) {
    val parts = rememberVoiceParts(settings, agent, extras)
    val session = parts.session
    val listenIn = listeningLanguage(settings.listenInAppLanguage)
    // Settings can change while it's open (they're read live).
    LaunchedEffect(settings, listenIn) {
        session.settings = settings
        parts.mouth.rate = settings.rate
        parts.ears.language = listenIn
    }
    LaunchedEffect(view) { session.onAgent(view) }
    val front = LocalAppInFront.current
    val unsent = rememberUnsent(session)
    val aloud = LocalReadAloud.current
    DisposableEffect(parts) {
        // Dictation in the box under it lets go of the recognizer first.
        MicTurn.giveWay()
        aloud?.stop()
        session.onAgent(view)
        parts.mouth.rate = settings.rate
        parts.ears.language = listenIn
        session.inFront(front.inFront)
        session.start(unsent)
        parts.focus.request()
        onDispose {
            session.end()
            parts.ears.destroy()
            parts.mouth.shutdown()
            parts.focus.abandon()
        }
    }
    LaunchedEffect(session) { session.keepTime() }
    LaunchedEffect(blocked) { blocked?.let(session::needsScreen) }
    PauseWhenAway(session)
    val phase by session.phase.collectAsStateWithLifecycle()
    val level by session.level.collectAsStateWithLifecycle()
    val engine by parts.ears.engine.collectAsStateWithLifecycle()
    LaunchedEffect(phase) { if (phase == VoicePhase.Ended) onExit() }
    KeepScreenOn(phase)
    BuzzWhenMicStops(phase)

    VoiceScreen(
        phase = phase,
        level = level,
        engine = engine,
        approval = view.approval,
        onTap = session::tap,
        onAnswer = agent::answer,
        onExit = { session.end() },
        extras = extras,
        sending = voiceSending(session, settings.pause),
    )
}

@Composable
private fun voiceSending(session: VoiceSession, pause: VoicePause): VoiceSending {
    var holding by remember { mutableStateOf(false) }
    return VoiceSending(
        pause,
        holding = holding,
        onHold = {
            holding = true
            session.hold()
        },
        onRelease = {
            holding = false
            session.release()
        },
    )
}

/**
 * What was said and not sent before the screen was recreated (a rotation), and [session]'s kept for the next time.
 * Read once: it starts the session.
 */
@Composable
private fun rememberUnsent(session: VoiceSession): String =
    rememberSaveable(session, saver = Saver<String, String>(save = { session.unsent }, restore = { it })) { "" }

/** The session with its recognizer, voice and audio focus, for as long as voice mode is open. */
@Composable
private fun rememberVoiceParts(settings: VoiceSettings, agent: VoiceAgent, extras: VoiceExtras): VoiceParts {
    val context = LocalContext.current.applicationContext
    val words = extras.words ?: rememberVoiceWords()
    val language = androidx.compose.ui.platform.LocalResources.current.configuration.locales[0]
    val agentNow = androidx.compose.runtime.rememberUpdatedState(agent)
    val own = rememberOwnSpeech(settings)
    val scope = rememberCoroutineScope()
    return remember {
        var holder: VoiceSession? = null
        val ears = SystemEars(context, words) { holder }
        val mouth = SystemMouth(context, words, language) { holder }
        val focus = voiceModeFocus(context) { holder }
        val either = OwnMouth(mouth, own, scope, words.speech.secret) { holder?.spoken(it) }
        val session = VoiceSession(ears, either, forwardingAgent { agentNow.value }, System::currentTimeMillis, settings, words, extras.rules)
        holder = session
        VoiceParts(session, ears, mouth, focus)
    }
}

/** [current]'s agent, whichever it is now: the session keeps one [VoiceAgent] while the chat's callbacks change. */
private fun forwardingAgent(current: () -> VoiceAgent): VoiceAgent = object : VoiceAgent {
    override fun send(text: String) = current().send(text)
    override fun answer(callId: String, approved: Boolean) = current().answer(callId, approved)
    override fun deny(key: String) = current().deny(key)
    override fun fill(key: String, text: String): String? = current().fill(key, text)
    override fun stop() = current().stop()
}

/**
 * No microphone in the background: leaving the screen pauses [session]. Nor while another app is in front (split
 * screen, a desktop window): the microphone and the voice stop until Locus is in front again.
 */
@Composable
private fun PauseWhenAway(session: VoiceSession) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) session.backgrounded() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val front = LocalAppInFront.current
    LaunchedEffect(session, front) { snapshotFlow { front.inFront }.collect { session.inFront(it) } }
}

private class VoiceParts(val session: VoiceSession, val ears: SystemEars, val mouth: SystemMouth, val focus: VoiceFocus)

/** When what is being said goes ([VoiceSettings.pause]), and holding the circle to talk. */
@androidx.compose.runtime.Immutable
internal class VoiceSending(
    val pause: VoicePause = VoicePause.LONGER,
    /** The circle is held down now. */
    val holding: Boolean = false,
    val onHold: () -> Unit = {},
    val onRelease: () -> Unit = {},
)

/**
 * Voice mode's one screen: what it's doing, the big circle to tap, an approval to answer, and Exit. [extras]: a coding
 * agent's name, its card (a permission, a question or the waiting message, scrolling in a bounded height so its buttons
 * and End stay in reach at any font size) and its status row (Stop). [sending]: while a message is being said, when it goes, and Send now.
 */
@Composable
internal fun VoiceScreen(
    phase: VoicePhase,
    level: Float,
    engine: VoiceEngine,
    approval: ApprovalRequest?,
    onTap: () -> Unit,
    onAnswer: (String, Boolean) -> Unit,
    onExit: () -> Unit,
    extras: VoiceExtras = VoiceExtras(),
    sending: VoiceSending = VoiceSending(),
) {
    val card = extras.card
    // At a large font the screen scrolls, and so it does with an approval waiting, whose card is as long as what it asks.
    val large = scrolls(extras) || approval != null
    // What is asked stands first then, so nothing that is heard or said meanwhile moves its buttons.
    val askedFirst = approval != null || (large && extras.asking)
    LocusScreen(title = stringResource(R.string.chat_voice_title), subtitle = engine.label, onBack = onExit) { bars ->
        val insets = screenContentPadding(bars).withoutBottomGap()
        val scroll = rememberScrollState()
        if (askedFirst) FromItsStart(scroll, approval?.key)
        Column(
            // The scroll starts under the title bar, so a card's start isn't behind it.
            Modifier.fillMaxSize().padding(top = insets.calculateTopPadding())
                .then(if (large) Modifier.verticalScroll(scroll) else Modifier)
                .padding(insets.withoutTop()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            MicSign(on = phase is VoicePhase.Listening)
            AskedFirst(approval, phase, onAnswer, card.takeIf { askedFirst })
            PhaseShown(
                phase, level, approval, extras, sending, onTap, onExit,
                compact = askedFirst || extras.asking || (large && card != null),
                modifier = when {
                    askedFirst -> Modifier.padding(vertical = Spacing.md).neverShorter(approval?.key)
                    large -> Modifier.padding(vertical = Spacing.md)
                    else -> Modifier.weight(1f)
                },
            )
            if (!askedFirst) card?.let { CardBelow(scrolls = large, it) }
            EndVoice(engine, onExit)
        }
    }
}

/** What is asked ([key]) is read from its first line, wherever the one before was left. */
@Composable
private fun FromItsStart(scroll: ScrollState, key: String?) = LaunchedEffect(key) { scroll.scrollTo(0) }

/** The microphone indicator: only while Locus is actually listening, in a row that is always as high. */
@Composable
private fun MicSign(on: Boolean) = Box(Modifier.height(VoiceSizes.indicatorRow), contentAlignment = Alignment.Center) {
    if (on) LocusChip(stringResource(R.string.chat_voice_mic_on), tone = Tone.Critical, icon = LocusIcons.Mic)
}

/** What waits for an answer, over the circle: the chat's approval, or a coding agent's [card]. */
@Composable
private fun AskedFirst(approval: ApprovalRequest?, phase: VoicePhase, onAnswer: (String, Boolean) -> Unit, card: (@Composable () -> Unit)?) {
    if (approval != null) VoiceApprovalCard(approval, phase, onAnswer)
    if (card != null) Column(Modifier.fillMaxWidth().padding(top = Spacing.lg)) { card() }
}

/** A coding agent's [card] under the circle: whole where the screen itself [scrolls] (a large font); otherwise it gets up to half the screen. */
@Composable
private fun CardBelow(scrolls: Boolean, card: @Composable () -> Unit) {
    val half = LocalConfiguration.current.screenHeightDp.dp * CARD_MAX_SHARE
    Column(Modifier.fillMaxWidth().then(if (scrolls) Modifier else Modifier.heightIn(max = half).verticalScroll(rememberScrollState()))) { card() }
}

/** The circle ([compact]: smaller, for a card's sake), what Locus is doing, the words of it, and what can be done about it. */
@Composable
private fun PhaseShown(
    phase: VoicePhase,
    level: Float,
    approval: ApprovalRequest?,
    extras: VoiceExtras,
    sending: VoiceSending,
    onTap: () -> Unit,
    onExit: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Orb(phase, level, onTap, sending, size = if (compact) VoiceSizes.orbCompact else VoiceSizes.orb)
        Spacer(Modifier.height(Spacing.xl))
        Text(
            phaseTitle(phase, extras.agentName),
            style = LocusType.screenTitle,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        // The approval's card says what is asked and why it takes a tap; not a second time here.
        val onCard = approval != null && (phase is VoicePhase.TapApproval || (phase as? VoicePhase.Speaking)?.kind == SpeechKind.PROMPT)
        val detail = if (onCard) "" else phaseDetail(phase, extras.agentName)
        if (detail.isNotBlank()) Detail(detail, listening = phase is VoicePhase.Listening)
        SendNow(phase, sending, onTap)
        if (phase is VoicePhase.Failed) FailureActions(phase.fix, onTap, onExit, extras.onReconnect)
        extras.status?.invoke()
    }
}

/** What was heard or is being said, scrolling in place; while [listening], at its end, where the new words are. */
@Composable
private fun Detail(text: String, listening: Boolean) {
    val scroll = rememberScrollState()
    LaunchedEffect(scroll, listening) { if (listening) snapshotFlow { scroll.maxValue }.collect { scroll.scrollTo(it) } }
    SupportingText(
        text,
        Modifier.padding(top = Spacing.sm).heightIn(max = VoiceSizes.detail).verticalScroll(scroll),
        style = LocusType.body,
        textAlign = TextAlign.Center,
    )
}

/**
 * Under what was heard so far: when it goes, and a button that sends it at once. Not a live region: TalkBack would talk
 * into the open microphone.
 */
@Composable
private fun SendNow(phase: VoicePhase, sending: VoiceSending, onSend: () -> Unit) {
    if (phase !is VoicePhase.Listening || phase.purpose != ListenFor.MESSAGE || phase.partial.isBlank()) return
    val hint = when {
        sending.holding -> R.string.chat_voice_goes_on_release
        sending.pause == VoicePause.LONGER -> R.string.chat_voice_goes_on_silence
        sending.pause == VoicePause.TAP -> R.string.chat_voice_goes_on_tap
        else -> null
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        if (hint != null) SupportingText(stringResource(hint), Modifier.padding(top = Spacing.md), textAlign = TextAlign.Center)
        OutlinedButton(onClick = onSend, modifier = Modifier.padding(top = Spacing.sm)) { Text(stringResource(R.string.chat_voice_send_now)) }
    }
}

/** What the recognizer does with speech, and End voice mode. */
@Composable
private fun EndVoice(engine: VoiceEngine, onExit: () -> Unit) = Column(Modifier.fillMaxWidth()) {
    SupportingText(
        stringResource(R.string.chat_voice_note, engine.note),
        Modifier.fillMaxWidth().padding(top = Spacing.lg),
        textAlign = TextAlign.Center,
    )
    Button(
        onClick = onExit,
        modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.lg).height(Sizes.row),
        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.surfaceVariant, contentColor = MaterialTheme.colorScheme.onSurface),
    ) {
        Icon(LocusIcons.Stop, contentDescription = null, modifier = Modifier.size(IconSize.medium))
        Spacer(Modifier.width(Spacing.sm))
        Text(stringResource(R.string.chat_voice_end), style = LocusType.cardTitle)
    }
}

/**
 * Whether the whole voice screen scrolls: at a large font, and on a short screen (a phone on its side) with a card or
 * Stop to show, so the orb, Stop, the card and End voice mode are all in reach.
 */
@Composable
private fun scrolls(extras: VoiceExtras): Boolean {
    val short = (extras.card != null || extras.status != null) && LocalConfiguration.current.screenHeightDp < SHORT_SCREEN_DP
    return LocalDensity.current.fontScale > LARGE_FONT || short
}

/** The screen inset without its extra gap above the navigation bar: the End button sits on it. */
@Composable
private fun PaddingValues.withoutBottomGap(): PaddingValues {
    val direction = LocalLayoutDirection.current
    return PaddingValues(
        start = calculateStartPadding(direction),
        end = calculateEndPadding(direction),
        top = calculateTopPadding(),
        bottom = calculateBottomPadding() - Spacing.xxl,
    )
}

@Composable
private fun PaddingValues.withoutTop(): PaddingValues {
    val direction = LocalLayoutDirection.current
    return PaddingValues(start = calculateStartPadding(direction), end = calculateEndPadding(direction), bottom = calculateBottomPadding())
}

/** What to do about a failure: the fix it names first, and trying again. Wraps (centred) when both don't fit, as at 200% font. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FailureActions(fix: VoiceFix, onRetry: () -> Unit, onExit: () -> Unit, onReconnect: () -> Unit) {
    val context = LocalContext.current
    FlowRow(
        Modifier.padding(top = Spacing.lg),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        when (fix) {
            VoiceFix.RETRY -> Button(onClick = onRetry) { Text(stringResource(R.string.chat_voice_try_again)) }
            VoiceFix.MIC_PERMISSION -> {
                Button(onClick = { openAppSettings(context) }) { Text(stringResource(R.string.chat_voice_allow_settings)) }
                TextButton(onClick = onRetry) { Text(stringResource(R.string.chat_voice_try_again)) }
            }
            VoiceFix.SPEECH_SETTINGS -> {
                Button(onClick = { openSpeechSettings(context) }) { Text(stringResource(R.string.chat_voice_speech_settings)) }
                TextButton(onClick = onRetry) { Text(stringResource(R.string.chat_voice_try_again)) }
            }
            VoiceFix.TTS_SETTINGS -> {
                Button(onClick = {
                    // Android's own page for it has no public name (Settings → Voice opens it the same way).
                    runCatching { context.startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
                        .onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) } }
                }) { Text(stringResource(R.string.chat_voice_tts_settings)) }
                TextButton(onClick = onRetry) { Text(stringResource(R.string.chat_voice_try_again)) }
            }
            VoiceFix.CHAT -> {
                Button(onClick = onExit) { Text(stringResource(R.string.chat_voice_back)) }
                TextButton(onClick = onRetry) { Text(stringResource(R.string.chat_voice_try_again)) }
            }
            // The agent's program ended: started again in place; voice mode goes on once it's back.
            VoiceFix.RECONNECT -> {
                Button(onClick = onReconnect) { Text(stringResource(R.string.external_reconnect)) }
                TextButton(onClick = onExit) { Text(stringResource(R.string.chat_voice_back)) }
            }
        }
    }
}

/** The big circle: grows with the voice while listening, breathes while working or talking. Tap: talk, interrupt or finish. */
@Composable
private fun Orb(phase: VoicePhase, level: Float, onTap: () -> Unit, sending: VoiceSending, size: androidx.compose.ui.unit.Dp = VoiceSizes.orb) {
    val listening = phase is VoicePhase.Listening
    val breathing = phase is VoicePhase.Working || phase is VoicePhase.Speaking
    val pulse = rememberInfiniteTransition(label = "orb").animateFloat(1f, 1.08f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "pulse")
    val voice by animateFloatAsState(if (listening) 1f + level * 0.35f else 1f, tween(90), label = "level")
    val scale = when {
        listening -> voice
        breathing -> pulse.value
        else -> 1f
    }
    val color = when (phase) {
        is VoicePhase.Listening -> MaterialTheme.colorScheme.primary
        is VoicePhase.Speaking -> Locus.colors.live
        is VoicePhase.TapApproval, is VoicePhase.TapScreen -> Locus.colors.caution
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    VoiceOrb(
        color = color,
        icon = when (phase) {
            is VoicePhase.Speaking -> LocusIcons.Speaker
            is VoicePhase.Working -> LocusIcons.Activity
            is VoicePhase.TapApproval -> LocusIcons.Tap
            else -> LocusIcons.Mic
        },
        contentDescription = tapLabel(phase),
        // Nothing to say: the card's buttons answer it.
        onTap = onTap.takeIf { phase !is VoicePhase.TapApproval },
        scale = scale,
        size = size,
        hold = OrbHold(stringResource(R.string.chat_voice_hold), sending.onHold, sending.onRelease),
    )
}

/**
 * As tall as this has been for [key]: words that come and go under a card don't change how far the screen scrolls, which
 * would move the card under a finger.
 */
@Composable
private fun Modifier.neverShorter(key: Any?): Modifier {
    val tallest = remember(key) { intArrayOf(0) }
    return layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        tallest[0] = maxOf(tallest[0], placeable.height)
        layout(placeable.width, tallest[0]) { placeable.place(0, 0) }
    }
}

/**
 * The approval waiting, in the chat card's parts ([ApprovalBody]): allow or deny by tap always; by voice only when
 * [VoiceApprovals] allows it, and why not otherwise. What voice hears next is under the buttons, which stay where they are.
 */
@Composable
private fun VoiceApprovalCard(request: ApprovalRequest, phase: VoicePhase, onAnswer: (String, Boolean) -> Unit) {
    val reason = VoiceApprovals.tapReason(request, rememberVoiceWords())
    LocusCard(Modifier.padding(top = Spacing.lg).fillMaxWidth(), outline = Locus.colors.caution.copy(alpha = Emphasis.toneOutline)) {
        ApprovalBody(request, diffHighlighter = dev.locus.feature.chat.ChatDiffHighlighter)
        if (reason != null) CardHint(stringResource(R.string.chat_voice_cannot_answer, reason), Locus.colors.onCautionContainer)
        AnswersLayout(
            deny = { DenyButton(onDeny = { onAnswer(request.key, false) }, label = stringResource(R.string.chat_voice_deny)) },
            allow = { Button(onClick = { onAnswer(request.key, true) }) { Text(stringResource(R.string.chat_voice_allow)) } },
            modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm),
        )
        if (reason == null) CardHint(stringResource(if (phase is VoicePhase.TapApproval) R.string.chat_voice_unclear else R.string.chat_voice_say))
    }
}

@Composable
private fun CardHint(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) =
    Text(text, Modifier.padding(top = Spacing.sm), style = LocusType.supporting, color = color)

/** Before the microphone is allowed: why it's needed, and how to allow it. */
@Composable
private fun MicPermission(denied: Boolean, onAsk: () -> Unit, onExit: () -> Unit) {
    val context = LocalContext.current
    LocusScreen(title = stringResource(R.string.chat_voice_title), onBack = onExit) { bars ->
    Column(
        Modifier.fillMaxSize().padding(screenContentPadding(bars)).padding(horizontal = Spacing.sm),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        IconTile(LocusIcons.Mic, size = IconSize.hero, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(Spacing.lg))
        Text(stringResource(R.string.chat_voice_needs_mic), Modifier.semantics { heading() }, style = LocusType.stateTitle, textAlign = TextAlign.Center)
        SupportingText(
            stringResource(R.string.chat_voice_privacy),
            Modifier.padding(top = Spacing.sm),
            style = LocusType.rowSupporting,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(Spacing.xl))
        Button(onClick = {
            // Asked and refused: Android won't ask again, so open Locus's app settings.
            if (denied) openAppSettings(context) else onAsk()
        }) { Text(stringResource(if (denied) R.string.chat_voice_allow_settings else R.string.chat_voice_allow_mic)) }
        TextButton(onClick = onExit) { Text(stringResource(R.string.chat_voice_not_now)) }
    }
    }
}

/** The phase in a few words; [agentName]: who speaks, where it isn't Locus (a coding agent's chat). */
@Composable
internal fun phaseTitle(phase: VoicePhase, agentName: String? = null): String = when (phase) {
    is VoicePhase.Idle -> phase.hint
    is VoicePhase.Listening -> when (phase.purpose) {
        ListenFor.MESSAGE -> stringResource(R.string.chat_voice_listening)
        ListenFor.APPROVAL -> stringResource(R.string.chat_voice_allow_or_deny)
        ListenFor.CONFIRM -> stringResource(R.string.chat_voice_say_confirm)
        ListenFor.DENY -> stringResource(R.string.chat_voice_listen_deny)
        ListenFor.FILL -> stringResource(R.string.chat_voice_listen_fill)
        ListenFor.STOP -> stringResource(R.string.chat_voice_listen_stop)
    }
    is VoicePhase.Working -> phase.status + "…"
    is VoicePhase.Speaking -> when (phase.kind) {
        SpeechKind.REPLY -> stringResource(R.string.chat_voice_speaking)
        SpeechKind.STATUS, SpeechKind.NOTICE -> agentName ?: stringResource(R.string.chat_voice_locus)
        SpeechKind.PROMPT -> agentName?.let { stringResource(R.string.chat_voice_agent_asks, it) } ?: stringResource(R.string.chat_voice_locus_asks)
    }
    is VoicePhase.TapApproval -> stringResource(R.string.chat_voice_tap_answer)
    is VoicePhase.TapScreen -> stringResource(R.string.chat_voice_tap_screen)
    is VoicePhase.Paused -> stringResource(R.string.chat_voice_paused)
    is VoicePhase.Failed -> stringResource(R.string.chat_voice_stopped)
    VoicePhase.Ended -> stringResource(R.string.chat_voice_ended)
}

@Composable
internal fun phaseDetail(phase: VoicePhase, agentName: String? = null): String = when (phase) {
    is VoicePhase.Listening -> phase.partial
    is VoicePhase.Speaking -> phase.text
    is VoicePhase.Working -> agentName?.let { stringResource(R.string.chat_voice_working_hint_agent, it) } ?: stringResource(R.string.chat_voice_working_hint)
    is VoicePhase.TapApproval -> phase.reason
    is VoicePhase.TapScreen -> phase.reason
    is VoicePhase.Paused -> if (phase.said.isEmpty()) phase.reason else phase.reason + "\n\n" + phase.said
    is VoicePhase.Failed -> phase.message
    is VoicePhase.Idle, VoicePhase.Ended -> ""
}

@Composable
private fun tapLabel(phase: VoicePhase): String = when (phase) {
    is VoicePhase.Speaking -> stringResource(R.string.chat_voice_tap_stop)
    is VoicePhase.Listening -> stringResource(R.string.chat_voice_tap_done)
    is VoicePhase.Paused -> stringResource(R.string.chat_voice_tap_go_on)
    is VoicePhase.Failed -> stringResource(R.string.chat_voice_try_again)
    else -> stringResource(R.string.chat_voice_tap_talk)
}

/** Voice mode's own words in the app's language; the composition's resources follow a language change. */
@Composable
internal fun rememberVoiceWords(): VoiceWords {
    val resources = androidx.compose.ui.platform.LocalResources.current
    return remember(resources) { voiceWords(resources) }
}

/** Where a question already ends a sentence, so "You can say…" needs no full stop before it. */
private val SENTENCE_ENDS = setOf('.', '?', '!', '。', '？', '！', '؟')

/** The most of the screen's height a coding agent's card takes before it scrolls. */
private const val CARD_MAX_SHARE = 0.5f

/** From this font scale the voice screen scrolls and shrinks its orb for an approval. */
private const val LARGE_FONT = 1.3f

/** Below this height (in dp, a phone in landscape) the voice screen scrolls when it has a card or Stop to show. */
private const val SHORT_SCREEN_DP = 480
