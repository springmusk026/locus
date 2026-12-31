package dev.locus.core.ui

import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.text.AnnotatedString

/** The line that says what a wider yes allows, and whether the user has it before them: read from its start, and its end in view now ([shown]). */
@Stable
internal class AllowedLine {
    val requester = BringIntoViewRequester()

    var shown by mutableStateOf(false)
        private set

    /** Read from its start to its end. */
    var whole by mutableStateOf(false)
        private set

    internal var text: AnnotatedString? = null
        private set
    private var width = 0f
    private var height = 0f

    /** Where it ends in the window. */
    internal var bottom by mutableFloatStateOf(0f)
        private set

    /** How far down it has been in view, without a gap. */
    private var read = 0f

    fun placed(line: AnnotatedString, at: LayoutCoordinates) {
        if (line != text) read = 0f
        text = line
        width = at.size.width.toFloat()
        height = at.size.height.toFloat()
        val top = at.positionInWindow().y
        val seen = at.boundsInWindow()
        val from = seen.top - top
        val to = seen.bottom - top
        if (seen.height > 0 && from <= read + ROUNDING) read = maxOf(read, to)
        bottom = top + height
        whole = height > 0 && read >= height - ROUNDING
        shown = whole && seen.height > 0 && to >= height - ROUNDING
    }

    /** Its next part of at most [page], or its end once it was read. */
    suspend fun bringIntoView(page: Float) {
        val part = minOf(page, height)
        val from = if (whole) height - part else read
        requester.bringIntoView(Rect(0f, from, width, minOf(from + part, height)))
    }

    private companion object {
        const val ROUNDING = 1f
    }
}
