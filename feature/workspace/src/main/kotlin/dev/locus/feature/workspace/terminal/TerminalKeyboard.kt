package dev.locus.feature.workspace.terminal

import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView

/**
 * Lowers the keyboard and lets go of focus once [noTerminal] turns true. The terminal raises the keyboard
 * itself (a tap asks InputMethodManager to show it for Termux's view), and removing that view doesn't
 * lower it: after the last tab closes (`exit`, then Enter, or Close in the menu) it stayed up over the
 * "No terminal open" screen, with nothing on screen to type into.
 */
@Composable
internal fun KeyboardDownWithoutTerminal(noTerminal: Boolean) {
    val view = LocalView.current
    val focus = LocalFocusManager.current
    LaunchedEffect(noTerminal) {
        if (noTerminal) {
            focus.clearFocus(force = true)
            hideKeyboard(view)
        }
    }
}

/** Hides the soft keyboard of [view]'s window, whichever view raised it. */
internal fun hideKeyboard(view: View) {
    view.context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
}
