package dev.locus.feature.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.BudgetMeter
import dev.locus.core.designsystem.ContextRing
import dev.locus.core.designsystem.compactCount
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.isLargeFont

/** An entry of a chat's menu ([ChatMenu]); [value] stands at its end ("64%"), and the ring for [fill] takes the [icon]'s place. */
@Immutable
internal class ChatMenuItem(
    val label: String,
    val icon: ImageVector? = null,
    val fill: Float? = null,
    val value: String? = null,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/** The top bar's ⋮ in Locus's chats and the coding agents': what the chat offers beside Share. Nothing to offer, no button. */
@Composable
internal fun ChatMenu(items: List<ChatMenuItem>, end: @Composable (close: () -> Unit) -> Unit = {}) {
    if (items.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(LocusIcons.More, contentDescription = stringResource(R.string.external_more)) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            ChatMenuItems(items) { open = false }
            end { open = false }
        }
    }
}

/** The entries themselves, out of their popup. */
@Composable
internal fun ChatMenuItems(items: List<ChatMenuItem>, close: () -> Unit) = items.forEach { item ->
    val large = isLargeFont()
    DropdownMenuItem(
        text = {
            Column {
                Text(item.label)
                // Beside a large label there is no room: "Task bud / get".
                if (large) item.value?.let { SupportingText(it, style = LocusType.mono) }
            }
        },
        leadingIcon = when {
            item.fill != null -> ({ ContextRing(item.fill, size = IconSize.medium) })
            item.icon != null -> ({ Icon(item.icon, contentDescription = null, modifier = Modifier.size(IconSize.medium)) })
            else -> null
        },
        trailingIcon = item.value?.takeIf { !large }?.let { { SupportingText(it, style = LocusType.mono) } },
        enabled = item.enabled,
        onClick = { close(); item.onClick() },
    )
}

/** How full the chat's memory is, in its menu: [fraction] of the context window, or the token [count] when the window isn't known. */
@Composable
internal fun memoryMenuItem(fraction: Float?, count: Long, onClick: () -> Unit) =
    ChatMenuItem(stringResource(R.string.chat_tokens_title), LocusIcons.Gauge, fraction, memoryValue(fraction, count), onClick = onClick)

/** What a running task has used of its budget ("38k / 200k"), in its chat's menu. */
@Composable
internal fun budgetMenuItem(meter: BudgetMeter, onClick: () -> Unit): ChatMenuItem? = budgetChip(LocalResources.current, meter)?.let {
    ChatMenuItem(stringResource(R.string.chat_budget_title), LocusIcons.Gauge, budgetFraction(meter), it, onClick = onClick)
}

/** How much is used of the limit [budgetChip] shows; null without one. */
internal fun budgetFraction(m: BudgetMeter): Float? = when {
    m.tokenLimit != null -> part(m.tokens.toDouble(), m.tokenLimit!!.toDouble())
    m.costLimit != null && m.costUsd != null -> part(m.costUsd!!, m.costLimit!!)
    m.timeLimitMs != null -> part(m.elapsedMs.toDouble(), m.timeLimitMs!!.toDouble())
    else -> null
}

private fun part(used: Double, of: Double): Float? = if (of > 0) (used / of).toFloat().coerceIn(0f, 1f) else null

@Composable
internal fun memoryValue(fraction: Float?, count: Long): String = fraction?.let { "${(it * PERCENT).toInt()}%" } ?: compactCount(count)

/** A memory this full (Locus is about to summarise the chat), or a budget this used up, shows in the top bar too, without opening the menu. */
internal fun nearlyFull(fraction: Float?): Boolean = fraction != null && fraction >= NEARLY_FULL

/** Where a level turns to caution everywhere (`levelColor`). */
private const val NEARLY_FULL = 0.8f

private const val PERCENT = 100
