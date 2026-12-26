package dev.locus.core.ui

import dev.locus.core.designsystem.directedBy
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import dev.locus.core.agent.tools.QuestionAnswer
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.designsystem.AccentTile
import dev.locus.core.designsystem.ChipVariant
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.accentFor
import dev.locus.core.model.AgentControlTools

/**
 * A question the agent is waiting on (`ask_user`), above the composer like the approval card. One
 * choice: a tap on a chip answers. Several: checkboxes and Send. "Other…" opens a text field; typing
 * a normal message in the composer answers too. A long question opens whole ([QuestionText]), and the card closes to
 * its first line ([QuestionToggle]).
 */
@Composable
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
fun QuestionCard(
    question: UserQuestion,
    onAnswer: (String, QuestionAnswer) -> Unit,
    modifier: Modifier = Modifier,
    /** False where there is no composer below (the full-screen browser): the card takes a typed answer itself. */
    composerBelow: Boolean = true,
) {
    var selected by rememberSaveable(question.callId) { mutableStateOf(listOf<String>()) }
    var other by rememberSaveable(question.callId) { mutableStateOf(false) }
    var otherText by rememberSaveable(question.callId) { mutableStateOf("") }
    var collapsed by rememberSaveable(question.callId) { mutableStateOf(false) }
    val brand = MaterialTheme.colorScheme.primary
    val hasOptions = question.options.isNotEmpty()
    // With no composer below, an open question gets its own answer field from the start.
    val typing = other || (!composerBelow && !hasOptions)
    // An answer sent confirms, like the composer's Send (docs/design/design-system.md, "Haptics").
    val haptics = dev.locus.core.designsystem.rememberLocusHaptics()
    fun send() {
        haptics.confirm()
        onAnswer(question.key, QuestionAnswer(question.options.filter { it in selected }, otherText.takeIf { typing }))
    }

    val large = largeFont()
    // Send (or the hint under the choices) scrolls into view in the dock when the card is taller than its room.
    val answers = remember { BringIntoViewRequester() }
    LaunchedEffect(question.callId) { answers.bringIntoView() }
    LocusCard(modifier, glow = brand, outline = brand.copy(alpha = Emphasis.toneOutline)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // At a large font the title gets the tile's width.
            if (!large) {
                val (accent, icon) = accentFor(AgentControlTools.ASK_USER)
                AccentTile(accent, icon, size = IconSize.tileSmall)
            }
            // A helper's question says which helper is asking.
            Text(
                question.origin?.let { stringResource(R.string.ui_question_origin_asks, it.label) } ?: stringResource(R.string.ui_question_title),
                Modifier.weight(1f).then(if (large) Modifier else Modifier.padding(start = Spacing.md)),
                style = LocusType.cardTitle,
            )
            QuestionToggle(collapsed, onToggle = { collapsed = !collapsed })
        }
        QuestionText(question.question, lines = 6, collapsed = collapsed)
        // What was picked or typed is kept above, so it's there when the card opens again.
        if (collapsed) return@LocusCard
        when {
            !hasOptions -> Unit
            !question.multi -> FlowRow(
                Modifier.fillMaxWidth().padding(top = Spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs),
            ) {
                question.options.forEach { option ->
                    LocusChip(option, tone = Tone.Brand, maxLines = Int.MAX_VALUE, onClick = { haptics.confirm(); onAnswer(question.key, QuestionAnswer(chosen = listOf(option))) })
                }
                if (question.allowOther) LocusChip(stringResource(R.string.ui_question_other), variant = ChipVariant.Filter, selected = other, onClick = { other = !other })
            }
            else -> Column(Modifier.fillMaxWidth().padding(top = Spacing.xs)) {
                question.options.forEach { option ->
                    CheckRow(option, checked = option in selected) { on -> selected = if (on) selected + option else selected - option }
                }
                if (question.allowOther) CheckRow(stringResource(R.string.ui_question_other), checked = other) { other = it }
            }
        }
        if (typing) {
            OutlinedTextField(
                value = otherText,
                onValueChange = { otherText = it },
                modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm),
                placeholder = { Text(stringResource(R.string.ui_question_answer_hint)) },
                maxLines = 4,
                textStyle = LocusType.body,
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = Spacing.sm).bringIntoViewRequester(answers), verticalAlignment = Alignment.CenterVertically) {
            if (composerBelow) {
                SupportingText(stringResource(if (hasOptions) R.string.ui_question_type_below_or else R.string.ui_question_type_below), Modifier.weight(1f))
            } else {
                Box(Modifier.weight(1f))
            }
            // One choice is answered by its chip; Send is for several picks or the user's own words.
            if (question.multi || typing) {
                Box(Modifier.padding(start = Spacing.sm)) {
                    Button(onClick = { send() }, enabled = selected.isNotEmpty() || (typing && otherText.isNotBlank())) { Text(stringResource(R.string.ui_question_send)) }
                }
            }
        }
    }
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
