package dev.locus.core.designsystem

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import kotlin.math.abs

/**
 * The scroll place of a list whose rows change places by themselves (a task that starts to run goes to another group, a card
 * comes in above the others). A lazy list keeps to the row it shows first, wherever that goes. This one stays at its top while
 * it is there; further down, the rows that didn't move stay where they are.
 *
 * [keys] are the items' keys from the top, at least as far as rows come, go and move.
 */
@Composable
fun rememberSteadyListState(keys: List<Any>): LazyListState {
    val list = rememberLazyListState()
    val seen = remember { arrayOf(keys) }
    // After composing and before the list is laid out, so the change never shows out of place.
    SideEffect {
        if (seen[0] != keys && !list.isScrollInProgress) list.stay(keys)
        seen[0] = keys
    }
    return list
}

/** Holds what is in sight where it is once the list's items are [keys]. */
private fun LazyListState.stay(keys: List<Any>) {
    if (firstVisibleItemIndex == 0 && firstVisibleItemScrollOffset == 0) return requestScrollToItem(0)
    val places = keys.withIndex().associate { (i, key) -> key to i }
    val steps = layoutInfo.visibleItemsInfo.mapNotNull { row -> places[row.key]?.let { row to it - row.index } }
    // What most rows in sight went by is the list growing or shrinking above them; a row that went further has moved.
    val step = steps.groupingBy { it.second }.eachCount().entries.sortedBy { abs(it.key) }.maxByOrNull { it.value }?.key ?: return
    val (row, _) = steps.first { it.second == step }
    if (row.index != firstVisibleItemIndex) requestScrollToItem(row.index + step, -row.offset)
}
