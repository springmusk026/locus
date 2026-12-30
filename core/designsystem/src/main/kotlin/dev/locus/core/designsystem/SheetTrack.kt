package dev.locus.core.designsystem

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/** What [SheetUpkeep] has to know about a sheet beyond Material's state. */
@Stable
internal class SheetTrack {
    /** Whether a finger is on it. */
    var held by mutableStateOf(false)
        private set

    /** Another one with every frame while the keyboard comes or goes, which holds a movement up. */
    var height by mutableIntStateOf(0)

    /** Follows [held]. In the first pass, so it is over before the release is acted on. */
    fun touches(): Modifier = Modifier.pointerInput(this) {
        awaitPointerEventScope {
            while (true) held = awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }
        }
    }
}
