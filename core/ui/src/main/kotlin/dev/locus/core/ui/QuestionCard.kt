package dev.locus.core.ui

import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.MainButton
import androidx.compose.material3.TextButton
import dev.locus.core.designsystem.directedBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import dev.locus.core.agent.tools.QuestionAnswer
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone

/**
 * A question the agent is waiting on (`ask_user`), above the composer like the approval card. One
 * choice: a tap on it answers. Several: checkboxes and Send. "Other…" opens a text field; typing
 * a normal message in the composer answers too. A long question opens whole ([QuestionText]), and the card closes to
 * its first line ([QuestionToggle]).
 */
@Composable
fun QuestionCard(
    question: UserQuestion,
    onAnswer: (String, QuestionAnswer) -> Unit,
    modifier: Modifier = Modifier,
    /** False where there is no composer below (the full-screen browser): the card takes a typed answer itself. */
    composerBelow: Boolean = true,
) = key(question.key) {
    // An answer can send the agent on, so it counts as an approval's does ([StillCard]).
    val still = rememberStillCard(question.key)
    var selected by rememberSaveable(question.callId) { mutableStateOf(listOf<String>()) }
    var other by rememberSaveable(question.callId) { mutableStateOf(false) }
    var otherText by rememberSaveable(question.callId) { mutableStateOf("") }
    var collapsed by rememberSaveable(question.callId) { mutableStateOf(false) }
    val hasOptions = question.options.isNotEmpty()
    // With no composer below, an open question gets its own answer field from the start.
    val typing = other || (!composerBelow && !hasOptions)
    val mic = answerMic(question, typing, collapsed, { otherText }) { otherText = it }
    // An answer sent confirms, like the composer's Send (docs/design/design-system.md, "Haptics").
    val haptics = dev.locus.core.designsystem.rememberLocusHaptics()
    fun send() {
        still.answer {
            haptics.confirm()
            mic?.finish()
            onAnswer(question.key, QuestionAnswer(question.options.filter { it in selected }, otherText.takeIf { typing }))
        }
    }

    StateSurface(Tone.Caution, modifier.standsStill(still), quietEnd = true) {
        QuestionHeader(
            // A helper's question says which helper is asking.
            question.origin?.let { stringResource(R.string.ui_question_origin_asks, it.label) } ?: stringResource(R.string.ui_question_title),
            question.question, collapsed, onToggle = { collapsed = !collapsed },
        )
        // What was picked or typed is kept above, so it's there when the card opens again.
        if (collapsed) return@StateSurface
        if (question.multi) {
            Picks(question, selected, other, onSelect = { selected = it }, onOther = { other = it })
        } else {
            Choices(question, typing = other, onChoose = { still.answer { haptics.confirm(); onAnswer(question.key, QuestionAnswer(chosen = listOf(it))) } }, onOther = { other = true }, Modifier.pressedOnceStill(still))
        }
        if (typing) AnswerField(otherText, mic, onChange = { otherText = it })
        Column(Modifier.fillMaxWidth().padding(top = Spacing.sm)) {
            // One choice is answered by its button; Send is for several picks or the user's own words.
            if (question.multi || typing) SendAnswer(ready = selected.isNotEmpty() || (typing && (otherText + mic?.partial.orEmpty()).isNotBlank()), onSend = ::send, Modifier.pressedOnceStill(still))
            if (composerBelow) TypeBelow(hasOptions)
        }
    }
}

/** The user's own words can be said while the card has a field for them; an open question with a composer below has its mic there. */
@Composable
private fun answerMic(question: UserQuestion, typing: Boolean, collapsed: Boolean, text: () -> String, onText: (String) -> Unit): AnswerMic? =
    if (typing && !collapsed) LocalAnswerDictation.current?.mic(question.question, text, onText) else null

@Composable
private fun SendAnswer(ready: Boolean, onSend: () -> Unit, modifier: Modifier = Modifier) = MainButton(stringResource(R.string.ui_question_send), onSend, modifier.fillMaxWidth(), enabled = ready)

@Composable
private fun TypeBelow(hasOptions: Boolean) =
    SupportingText(stringResource(if (hasOptions) R.string.ui_question_type_below_or else R.string.ui_question_type_below), Modifier.padding(vertical = Spacing.sm))

/** One of several: a tap on it answers. */
@Composable
private fun Choices(question: UserQuestion, typing: Boolean, onChoose: (String) -> Unit, onOther: () -> Unit, modifier: Modifier = Modifier) {
    if (question.options.isEmpty()) return
    Column(modifier.fillMaxWidth().padding(top = Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        question.options.forEach { option -> MainButton(option, { onChoose(option) }, Modifier.fillMaxWidth(), tonal = true) }
        if (question.allowOther && !typing) TextButton(onClick = onOther, Modifier.fillMaxWidth()) { Text(stringResource(R.string.ui_question_other)) }
    }
}

/** Several of them: a check each, and Send below. */
@Composable
private fun Picks(question: UserQuestion, selected: List<String>, other: Boolean, onSelect: (List<String>) -> Unit, onOther: (Boolean) -> Unit) {
    if (question.options.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(top = Spacing.xs)) {
        question.options.forEach { option -> CheckRow(option, checked = option in selected) { on -> onSelect(if (on) selected + option else selected - option) } }
        if (question.allowOther) CheckRow(stringResource(R.string.ui_question_other), checked = other, onChange = onOther)
    }
}

@Composable
private fun AnswerField(text: String, mic: AnswerMic?, onChange: (String) -> Unit) = Column(Modifier.fillMaxWidth()) {
    mic?.Strip()
    OutlinedTextField(
        value = text,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm),
        placeholder = { Text(stringResource(R.string.ui_question_answer_hint)) },
        trailingIcon = mic?.let { { it.Button() } },
        maxLines = 4,
        textStyle = LocusType.body,
    )
}

@Composable
private fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget).toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(label, Modifier.padding(start = Spacing.sm), style = LocusType.rowSupporting.directedBy(label))
    }
}
