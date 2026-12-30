package dev.locus.feature.chat

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Whether a file row's menu ([FileListRow]) is open. */
@Stable
internal class RowMenu {
    var open by mutableStateOf(false)
}
