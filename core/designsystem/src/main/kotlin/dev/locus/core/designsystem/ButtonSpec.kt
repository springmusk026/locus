package dev.locus.core.designsystem

import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * What a button says and does, for [MainButton] and [JoinedButtons]. [busy] shows a spinner in place of [icon] and takes no
 * taps. [onLongClick] is a second way in ("Deny with a reason"), which TalkBack offers as [longClickLabel]. [tone] is
 * Critical on a main button that deletes or can't be undone. [modifier] is for what only this button needs (a focus
 * requester, custom actions).
 */
@Immutable
data class ButtonSpec(
    val label: String,
    val onClick: () -> Unit,
    val modifier: Modifier = Modifier,
    val icon: ImageVector? = null,
    val enabled: Boolean = true,
    val busy: Boolean = false,
    val longClickLabel: String? = null,
    val onLongClick: (() -> Unit)? = null,
    val tone: Tone = Tone.Brand,
)
