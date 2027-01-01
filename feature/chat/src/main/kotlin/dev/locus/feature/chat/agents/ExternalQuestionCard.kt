package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AcpElicitAnswer
import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitValue
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.acp.SecretLevel
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.core.ui.QuestionHeader
import dev.locus.core.ui.StillCard
import dev.locus.core.ui.pressedOnceStill
import dev.locus.core.ui.rememberStillCard
import dev.locus.core.ui.standsStill
import dev.locus.core.ui.QuestionText
import dev.locus.feature.chat.R
import dev.locus.feature.chat.voice.MicTurn

/**
 * The agent asks the user something (ACP `elicitation/create`, docs/design/external-agents.md, "Questions"): a form
 * of text, choice, yes/no and number fields, or a link to open. Send answers it, Decline says no, Not now leaves it
 * unanswered (cancel). Nothing is sent that the form's schema refuses; the field says why. A long message opens whole
 * ([QuestionText]), and the card closes to its first line ([QuestionToggle]).
 */
@Composable
internal fun ExternalQuestionCard(
    question: ExternalQuestion,
    agentName: String,
    actions: ExternalQuestionActions,
    /** Values filled in by voice mode (a spoken answer): shown in the fields, which the user can still change. */
    suggested: VoiceSuggestion? = null,
) = key(question.id) {
    // What is sent goes to the agent, a link opens: both count as an approval's answer does ([StillCard]).
    val still = rememberStillCard(question.id)
    StateSurface(Tone.Caution, Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs).standsStill(still)) {
        val request = question.request
        var collapsed by rememberSaveable(question.id) { mutableStateOf(false) }
        // Kept outside the card: a collapsed card, or a turned phone, keeps what was filled in.
        val form = rememberForm(question, suggested, actions.forms)
        val title = stringResource(if (request.mode == AcpElicitation.Mode.URL) R.string.external_link_title else R.string.external_question_title, agentName)
        val message = request.message.ifBlank { request.title.orEmpty() }
        QuestionHeader(title, message, collapsed, onToggle = { collapsed = !collapsed })
        request.description?.takeIf { !collapsed && it.isNotBlank() && it != message }?.let { QuestionText(it, lines = 4, collapsed = false, style = LocusType.supporting) }
        when {
            collapsed -> Unit
            request.mode == AcpElicitation.Mode.URL -> LinkBody(question, agentName, actions, still)
            !request.answerable -> Unsupported(question, agentName, actions, still)
            else -> FormBody(question, actions, form, still)
        }
    }
}

/**
 * What was filled into the chat's open questions, kept by its view model, so turning the phone loses none of it. In memory
 * only, never in a saved state, which Android writes to disk: a form may ask for a password.
 */
internal class QuestionForms {
    private val byId = mutableMapOf<Long, FormState>()

    fun of(question: ExternalQuestion, suggested: VoiceSuggestion?): FormState = byId.getOrPut(question.id) { FormState(question.request, suggested) }

    /** Forgets the forms of questions not in [open] any more. */
    fun keep(open: Set<Long>) {
        byId.keys.retainAll(open)
    }
}

/** What the user (or voice) filled into a form so far. */
internal class FormState(request: AcpElicitation, suggested: VoiceSuggestion?) {
    private var filled: VoiceSuggestion? = suggested
    var values by mutableStateOf(startValues(request).let { v -> suggested?.applyTo(v) ?: v })

    /** What's typed in number fields, as typed: "1." is on the way to a number, not one yet. */
    var typed by mutableStateOf(request.fields.filterIsInstance<AcpElicitField.Number>().associate { f -> f.name to values[f.name].shown() })
    var tried by mutableStateOf(false)

    /** Puts voice's answer in, each one once: a card shown again keeps what the user changed since. */
    fun fill(suggested: VoiceSuggestion) {
        if (suggested !== filled) values = suggested.applyTo(values)
        filled = suggested
    }
}

@Composable
private fun rememberForm(question: ExternalQuestion, suggested: VoiceSuggestion?, forms: QuestionForms?): FormState {
    val form = remember(question.id, forms) { forms?.of(question, suggested) ?: FormState(question.request, suggested) }
    // A new spoken answer goes into the fields; what the user changed since stays where voice didn't fill.
    // Each fill counts ([VoiceSuggestion.seq]): the same answer said again after a change on the card still goes in.
    androidx.compose.runtime.LaunchedEffect(question.id, suggested?.seq) { suggested?.let(form::fill) }
    return form
}

@Composable
private fun FormBody(question: ExternalQuestion, actions: ExternalQuestionActions, form: FormState, still: StillCard) = Column(Modifier.fillMaxWidth()) {
    val request = question.request
    val values = form.values
    // Checked when the values change, not on every frame: an agent's pattern runs here (AcpPattern bounds it).
    val problems = remember(values) { request.problems(values) }
    Column(Modifier.fillMaxWidth().padding(top = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        request.fields.forEach { field ->
            val problem = problems[field.name]?.takeIf { form.tried }
            val set = { v: AcpElicitValue? -> form.values = form.values.let { if (v == null) it - field.name else it + (field.name to v) } }
            when (field) {
                is AcpElicitField.Text -> TextInput(
                    field, values.text(field), problem, request.masks(field),
                    // None in a form that asks for a secret: it could go into the wrong field, in plain sight.
                    dictateAfter = { form.values.text(field) }.takeIf { request.secretLevel != SecretLevel.CERTAIN },
                ) { set(AcpElicitValue.Text(it)) }
                is AcpElicitField.Choice -> ChoiceInput(field, (values[field.name] as? AcpElicitValue.Text)?.value, problem) { set(it?.let(AcpElicitValue::Text)) }
                is AcpElicitField.Multi -> MultiInput(field, (values[field.name] as? AcpElicitValue.Many)?.values.orEmpty(), problem) { set(AcpElicitValue.Many(it)) }
                is AcpElicitField.Number -> NumberInput(field, form.typed[field.name].orEmpty(), problem) { text ->
                    form.typed = form.typed + (field.name to text)
                    set(numberValue(field, text))
                }
                is AcpElicitField.Bool -> BoolInput(field, (values[field.name] as? AcpElicitValue.Bool)?.value == true, problem) { set(AcpElicitValue.Bool(it)) }
            }
        }
    }
    QuestionButtons(
        still,
        primary = stringResource(R.string.external_question_send),
        onPrimary = {
            // What is being said goes along, so the form is read and checked after it.
            MicTurn.giveWay()
            val now = form.values
            if (request.problems(now).isEmpty()) {
                actions.onAnswer(question.id, AcpElicitAnswer.Accept(now.filterValues { !it.empty }))
            } else {
                form.tried = true
            }
        },
        onDecline = { actions.onAnswer(question.id, AcpElicitAnswer.Decline) },
        onNotNow = { actions.onAnswer(question.id, AcpElicitAnswer.Cancel) },
    )
    if (form.tried && problems.isNotEmpty()) WrappingStatusLine(stringResource(R.string.external_question_fix), Tone.Critical, Modifier.padding(top = Spacing.xs), maxLines = 4)
}

private fun Map<String, AcpElicitValue>.text(field: AcpElicitField.Text): String = (this[field.name] as? AcpElicitValue.Text)?.value.orEmpty()

/** A form with a required field Locus can't show: it can only be declined (the spec forbids guessing a control). */
@Composable
private fun Unsupported(question: ExternalQuestion, agentName: String, actions: ExternalQuestionActions, still: StillCard) = Column(Modifier.fillMaxWidth()) {
    SupportingText(stringResource(R.string.external_question_unsupported, agentName), Modifier.padding(top = Spacing.sm))
    QuestionButtons(
        still,
        primary = stringResource(R.string.external_question_decline),
        onPrimary = { actions.onAnswer(question.id, AcpElicitAnswer.Decline) },
        onDecline = null,
        onNotNow = { actions.onAnswer(question.id, AcpElicitAnswer.Cancel) },
    )
}

/**
 * A link the agent wants opened (a sign-in, a payment page): the whole address and its host shown before anything
 * opens, a warning when the host needs a second look, and it opens in the browser, never inside Locus.
 */
@Composable
private fun LinkBody(question: ExternalQuestion, agentName: String, actions: ExternalQuestionActions, still: StillCard) = Column(Modifier.fillMaxWidth()) {
    val request = question.request
    val url = request.url.orEmpty()
    val context = androidx.compose.ui.platform.LocalContext.current
    var failed by remember(question.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Text(stringResource(R.string.external_link_host, request.host ?: url), style = LocusType.rowTitle)
        CommandBlock(url, wrap = true)
        if (request.suspicious && request.openable) WrappingStatusLine(stringResource(R.string.external_link_warning), Tone.Critical, maxLines = 4)
    }
    if (question.opened) {
        SupportingText(stringResource(R.string.external_link_waiting, agentName), Modifier.padding(top = Spacing.sm))
        MainButton(stringResource(R.string.external_link_done), { still.answer { actions.onDone(question.id) } }, Modifier.pressedOnceStill(still).fillMaxWidth().padding(top = Spacing.lg))
        return@Column
    }
    if (!request.openable) {
        // Not a web address (another app's scheme, a file): it can only be declined here.
        WrappingStatusLine(stringResource(R.string.external_link_not_web, agentName), Tone.Critical, Modifier.padding(top = Spacing.sm), maxLines = 4)
        QuestionButtons(
            still,
            primary = stringResource(R.string.external_question_decline),
            onPrimary = { actions.onAnswer(question.id, AcpElicitAnswer.Decline) },
            onDecline = null,
            onNotNow = { actions.onAnswer(question.id, AcpElicitAnswer.Cancel) },
        )
        return@Column
    }
    if (failed) WrappingStatusLine(stringResource(R.string.external_link_failed), Tone.Critical, Modifier.padding(top = Spacing.sm), maxLines = 4)
    QuestionButtons(
        still,
        primary = stringResource(R.string.external_link_open),
        onPrimary = {
            // The browser first: the agent hears the user consented only once the address shown above is open.
            failed = !openInBrowser(context, url)
            if (!failed) actions.onAnswer(question.id, AcpElicitAnswer.Accept(emptyMap()))
        },
        onDecline = { actions.onAnswer(question.id, AcpElicitAnswer.Decline) },
        onNotNow = { actions.onAnswer(question.id, AcpElicitAnswer.Cancel) },
    )
}

/** Decline beside the filled [primary], as Deny and Allow; Not now under them. */
@Composable
private fun QuestionButtons(still: StillCard, primary: String, onPrimary: () -> Unit, onDecline: (() -> Unit)?, onNotNow: () -> Unit) {
    val haptics = dev.locus.core.designsystem.rememberLocusHaptics()
    val send = { still.answer { haptics.confirm(); onPrimary() } }
    Column(Modifier.pressedOnceStill(still).fillMaxWidth().padding(top = Spacing.lg), horizontalAlignment = Alignment.CenterHorizontally) {
        if (onDecline == null) MainButton(primary, send, Modifier.fillMaxWidth())
        else JoinedButtons(quiet = ButtonSpec(stringResource(R.string.external_question_decline), { still.answer(onDecline) }), main = ButtonSpec(primary, send))
        TextButton(onClick = { still.answer(onNotNow) }) { Text(stringResource(R.string.external_question_not_now)) }
    }
}
