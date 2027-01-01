package dev.locus.core.designsystem

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * A small stroke icon set, drawn on a 24-unit grid with 1.8 strokes. Tinted by `Icon`. An icon that points
 * along the reading direction (back, forward, a chevron, undo) is `autoMirror`: `Icon` flips it in a
 * right-to-left layout.
 */
object LocusIcons {
    private fun icon(name: String, autoMirror: Boolean = false, block: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = autoMirror).path(
            stroke = SolidColor(Color.Black), // design-exception: vector mask, Icon tints it
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = block,
        ).build()

    val Send = icon("send") { moveTo(12f, 19f); lineTo(12f, 5f); moveTo(6f, 11f); lineTo(12f, 5f); lineTo(18f, 11f) }
    val Stop = icon("stop") { moveTo(7f, 7f); lineTo(17f, 7f); lineTo(17f, 17f); lineTo(7f, 17f); close() }
    val Add = icon("add") { moveTo(12f, 5f); lineTo(12f, 19f); moveTo(5f, 12f); lineTo(19f, 12f) }
    val Back = icon("back", autoMirror = true) { moveTo(19f, 12f); lineTo(5f, 12f); moveTo(11f, 6f); lineTo(5f, 12f); lineTo(11f, 18f) }
    val Close = icon("close") { moveTo(6f, 6f); lineTo(18f, 18f); moveTo(18f, 6f); lineTo(6f, 18f) }
    val Check = icon("check") { moveTo(5f, 12.5f); lineTo(10f, 17.5f); lineTo(19f, 7f) }
    val ChevronRight = icon("chevron", autoMirror = true) { moveTo(9f, 6f); lineTo(15f, 12f); lineTo(9f, 18f) }
    val ChevronLeft = icon("chevron_left", autoMirror = true) { moveTo(15f, 6f); lineTo(9f, 12f); lineTo(15f, 18f) }
    /**
     * [ChevronRight] that never mirrors, for turning to point down or up (a section that opens, move up):
     * a mirrored chevron turned 90° would point the other way in a right-to-left layout.
     */
    val Disclosure = icon("disclosure") { moveTo(9f, 6f); lineTo(15f, 12f); lineTo(9f, 18f) }
    /** Run again: a circular arrow. */
    val Regenerate = icon("regenerate") {
        moveTo(19.5f, 12f); arcTo(7.5f, 7.5f, 0f, true, true, 17.3f, 6.7f)
        moveTo(19.5f, 3.5f); lineTo(19.5f, 8f); lineTo(15f, 8f)
    }
    /** A fork: one line splitting in two (branches, forked chats). */
    val Branch = icon("branch") {
        moveTo(7f, 4f); lineTo(7f, 20f)
        moveTo(7f, 14f); curveTo(7f, 10f, 17f, 11f, 17f, 7f); lineTo(17f, 4f)
        moveTo(4.5f, 6.5f); lineTo(7f, 4f); lineTo(9.5f, 6.5f)
        moveTo(14.5f, 6.5f); lineTo(17f, 4f); lineTo(19.5f, 6.5f)
    }
    val Settings = icon("settings") {
        moveTo(4f, 7f); lineTo(14f, 7f); moveTo(18f, 7f); lineTo(20f, 7f)
        moveTo(14f, 5f); lineTo(14f, 9f); moveTo(18f, 5f); lineTo(18f, 9f)
        moveTo(4f, 17f); lineTo(6f, 17f); moveTo(10f, 17f); lineTo(20f, 17f)
        moveTo(6f, 15f); lineTo(6f, 19f); moveTo(10f, 15f); lineTo(10f, 19f)
    }
    val Folder = icon("folder") {
        moveTo(3.5f, 7f); lineTo(3.5f, 18f); lineTo(20.5f, 18f); lineTo(20.5f, 8.5f); lineTo(11.5f, 8.5f); lineTo(9.5f, 6f); lineTo(4.5f, 6f); close()
    }
    val File = icon("file") {
        moveTo(6f, 3.5f); lineTo(14f, 3.5f); lineTo(18.5f, 8f); lineTo(18.5f, 20.5f); lineTo(6f, 20.5f); close()
        moveTo(14f, 3.5f); lineTo(14f, 8f); lineTo(18.5f, 8f)
    }
    val Activity = icon("activity") { moveTo(3f, 12f); lineTo(7f, 12f); lineTo(10f, 5f); lineTo(14f, 19f); lineTo(17f, 12f); lineTo(21f, 12f) }
    val Chats = icon("chats") {
        moveTo(4f, 5f); lineTo(20f, 5f); lineTo(20f, 16f); lineTo(10f, 16f); lineTo(6f, 19.5f); lineTo(6f, 16f); lineTo(4f, 16f); close()
    }
    val Trash = icon("trash") {
        moveTo(4.5f, 7f); lineTo(19.5f, 7f); moveTo(9.5f, 7f); lineTo(9.5f, 4.5f); lineTo(14.5f, 4.5f); lineTo(14.5f, 7f)
        moveTo(6.5f, 7f); lineTo(7.5f, 20f); lineTo(16.5f, 20f); lineTo(17.5f, 7f)
    }
    val Restore = icon("restore", autoMirror = true) { moveTo(4f, 9f); lineTo(15f, 9f); arcTo(5f, 5f, 0f, false, true, 15f, 19f); lineTo(9f, 19f); moveTo(8f, 5f); lineTo(4f, 9f); lineTo(8f, 13f) }
    /** Summarise (compact) a conversation: two lines with arrows pressing in from above and below. */
    val Compact = icon("compact") {
        moveTo(5f, 10.5f); lineTo(19f, 10.5f); moveTo(5f, 13.5f); lineTo(19f, 13.5f)
        moveTo(12f, 3f); lineTo(12f, 7.5f); moveTo(9f, 4.5f); lineTo(12f, 7.5f); lineTo(15f, 4.5f)
        moveTo(12f, 21f); lineTo(12f, 16.5f); moveTo(9f, 19.5f); lineTo(12f, 16.5f); lineTo(15f, 19.5f)
    }
    val Import = icon("import") { moveTo(12f, 4f); lineTo(12f, 15f); moveTo(7.5f, 10.5f); lineTo(12f, 15f); lineTo(16.5f, 10.5f); moveTo(5f, 19.5f); lineTo(19f, 19.5f) }
    val Library = icon("library") {
        moveTo(4f, 5f); lineTo(9f, 5f); lineTo(9f, 19f); lineTo(4f, 19f); close()
        moveTo(9f, 7f); lineTo(14f, 7f); lineTo(14f, 19f); lineTo(9f, 19f)
        moveTo(14.5f, 6.5f); lineTo(18.5f, 5.5f); lineTo(21f, 18f); lineTo(17f, 19f); close()
    }
    val Clock = icon("clock") {
        moveTo(12f, 3.5f); arcTo(8.5f, 8.5f, 0f, true, true, 11.99f, 3.5f); close()
        moveTo(12f, 7.5f); lineTo(12f, 12f); lineTo(15f, 14f)
    }
    val More = icon("more") {
        // Rings whose stroke meets in the middle: dots 3.6 units wide, as heavy as the set's lines look.
        for (y in listOf(5.5f, 12f, 18.5f)) {
            moveTo(12.9f, y); arcTo(0.9f, 0.9f, 0f, true, true, 11.1f, y); arcTo(0.9f, 0.9f, 0f, true, true, 12.9f, y); close()
        }
    }
    val Mic = icon("mic") {
        moveTo(9f, 6.5f); arcTo(3f, 3f, 0f, false, true, 15f, 6.5f); lineTo(15f, 11.5f); arcTo(3f, 3f, 0f, false, true, 9f, 11.5f); close()
        moveTo(6f, 11f); arcTo(6f, 6f, 0f, false, false, 18f, 11f)
        moveTo(12f, 17f); lineTo(12f, 20.5f)
    }
    /** A hand about to tap: only a tap on the screen answers this. */
    val Tap = icon("tap") {
        moveTo(9f, 14f); lineTo(9f, 5f); arcTo(1.5f, 1.5f, 0f, false, true, 12f, 5f); lineTo(12f, 11f)
        lineTo(16.6f, 12f); arcTo(2.5f, 2.5f, 0f, false, true, 18.5f, 14.7f); lineTo(18f, 17.8f)
        arcTo(3.2f, 3.2f, 0f, false, true, 14.8f, 20.5f); lineTo(12f, 20.5f); arcTo(3.2f, 3.2f, 0f, false, true, 9.4f, 19.2f)
        lineTo(5.9f, 14.7f); arcTo(1.5f, 1.5f, 0f, false, true, 8.2f, 12.8f); lineTo(9f, 13.7f)
    }
    /** A voice: bars of a sound wave. Speech coming in or going out (interrupting by speaking). */
    val Waveform = icon("waveform") {
        moveTo(4f, 10.5f); lineTo(4f, 13.5f)
        moveTo(8f, 7.5f); lineTo(8f, 16.5f)
        moveTo(12f, 4.5f); lineTo(12f, 19.5f)
        moveTo(16f, 8.5f); lineTo(16f, 15.5f)
        moveTo(20f, 10.5f); lineTo(20f, 13.5f)
    }
    val Terminal = icon("terminal") {
        moveTo(3.5f, 5f); lineTo(20.5f, 5f); lineTo(20.5f, 19f); lineTo(3.5f, 19f); close()
        moveTo(7f, 9.5f); lineTo(10f, 12f); lineTo(7f, 14.5f); moveTo(12f, 15f); lineTo(16.5f, 15f)
    }
    /** A processor chip: a model running on the phone's own hardware (the LiteRT engine). */
    val Chip = icon("chip") {
        moveTo(7f, 7f); lineTo(17f, 7f); lineTo(17f, 17f); lineTo(7f, 17f); close()
        moveTo(10f, 3.5f); lineTo(10f, 7f); moveTo(14f, 3.5f); lineTo(14f, 7f)
        moveTo(10f, 17f); lineTo(10f, 20.5f); moveTo(14f, 17f); lineTo(14f, 20.5f)
        moveTo(3.5f, 10f); lineTo(7f, 10f); moveTo(3.5f, 14f); lineTo(7f, 14f)
        moveTo(17f, 10f); lineTo(20.5f, 10f); moveTo(17f, 14f); lineTo(20.5f, 14f)
    }
    /** Stacked layers: a model's weights in one file (a GGUF model, the llama.cpp engine). */
    val Layers = icon("layers") {
        moveTo(12f, 4f); lineTo(20f, 8f); lineTo(12f, 12f); lineTo(4f, 8f); close()
        moveTo(4f, 12f); lineTo(12f, 16f); lineTo(20f, 12f)
        moveTo(4f, 16f); lineTo(12f, 20f); lineTo(20f, 16f)
    }
    val Phone = icon("phone") {
        moveTo(7.5f, 3f); lineTo(16.5f, 3f); lineTo(16.5f, 21f); lineTo(7.5f, 21f); close()
        moveTo(11f, 18f); lineTo(13f, 18f)
    }
    /** A camera body with its lens. */
    val Camera = icon("camera") {
        moveTo(3.5f, 8f); lineTo(7.5f, 8f); lineTo(9f, 5.5f); lineTo(15f, 5.5f); lineTo(16.5f, 8f); lineTo(20.5f, 8f); lineTo(20.5f, 19f); lineTo(3.5f, 19f); close()
        moveTo(12f, 10f); arcTo(3.25f, 3.25f, 0f, true, true, 11.99f, 10f); close()
    }
    val Plug = icon("plug") {
        moveTo(9f, 3.5f); lineTo(9f, 8f); moveTo(15f, 3.5f); lineTo(15f, 8f)
        moveTo(6.5f, 8f); lineTo(17.5f, 8f); lineTo(17.5f, 11f); arcTo(5.5f, 5.5f, 0f, false, true, 6.5f, 11f); close()
        moveTo(12f, 16.5f); lineTo(12f, 20.5f)
    }
    val Sparkle = icon("sparkle") {
        moveTo(12f, 3f); curveTo(12.6f, 8.5f, 15.5f, 11.4f, 21f, 12f); curveTo(15.5f, 12.6f, 12.6f, 15.5f, 12f, 21f)
        curveTo(11.4f, 15.5f, 8.5f, 12.6f, 3f, 12f); curveTo(8.5f, 11.4f, 11.4f, 8.5f, 12f, 3f); close()
    }
    val Globe = icon("globe") {
        moveTo(12f, 3.5f); arcTo(8.5f, 8.5f, 0f, true, true, 11.99f, 3.5f); close()
        moveTo(3.5f, 12f); lineTo(20.5f, 12f)
        moveTo(12f, 3.5f); curveTo(9.2f, 6.5f, 9.2f, 17.5f, 12f, 20.5f)
        moveTo(12f, 3.5f); curveTo(14.8f, 6.5f, 14.8f, 17.5f, 12f, 20.5f)
    }
    val Tool = icon("tool") {
        moveTo(14.5f, 4.5f); arcTo(4.5f, 4.5f, 0f, false, false, 19.5f, 9.5f); lineTo(17f, 9.5f); lineTo(14.5f, 7f); close()
        moveTo(15.5f, 8.5f); lineTo(5f, 19f)
    }
    /** A tool crossed out: a model that can't call tools (the model sheet's rows). */
    val ToolOff = icon("tool_off") {
        moveTo(14.5f, 4.5f); arcTo(4.5f, 4.5f, 0f, false, false, 19.5f, 9.5f); lineTo(17f, 9.5f); lineTo(14.5f, 7f); close()
        moveTo(15.5f, 8.5f); lineTo(5f, 19f)
        moveTo(4f, 4f); lineTo(20f, 20f)
    }
    val Copy = icon("copy") {
        moveTo(9f, 8.5f); lineTo(19.5f, 8.5f); lineTo(19.5f, 20f); lineTo(9f, 20f); close()
        moveTo(15f, 8.5f); lineTo(15f, 4f); lineTo(4.5f, 4f); lineTo(4.5f, 15.5f); lineTo(9f, 15.5f)
    }
    val Play = icon("play") { moveTo(8f, 5.5f); lineTo(18.5f, 12f); lineTo(8f, 18.5f); close() }
    val Pause = icon("pause") { moveTo(8.5f, 6f); lineTo(8.5f, 18f); moveTo(15.5f, 6f); lineTo(15.5f, 18f) }

    /** To the part before, and after, of what plays. As [Play], they never mirror: a player looks the same in every script. */
    val PreviousPart = icon("previous_part") { moveTo(18f, 6f); lineTo(9f, 12f); lineTo(18f, 18f); close(); moveTo(5.5f, 6f); lineTo(5.5f, 18f) }
    val NextPart = icon("next_part") { moveTo(6f, 6f); lineTo(15f, 12f); lineTo(6f, 18f); close(); moveTo(18.5f, 6f); lineTo(18.5f, 18f) }
    val Search = icon("search") {
        moveTo(10.5f, 4f); arcTo(6.5f, 6.5f, 0f, true, true, 10.49f, 4f); close()
        moveTo(15.2f, 15.2f); lineTo(20f, 20f)
    }
    val Key = icon("key") {
        moveTo(8f, 10f); arcTo(4f, 4f, 0f, true, true, 7.99f, 10f); close()
        moveTo(11.5f, 13.5f); lineTo(19.5f, 13.5f); moveTo(16.5f, 13.5f); lineTo(16.5f, 17f); moveTo(19.5f, 13.5f); lineTo(19.5f, 16f)
    }
    val Shield = icon("shield") {
        moveTo(12f, 3.5f); lineTo(19f, 6.5f); lineTo(19f, 11.5f); curveTo(19f, 16f, 16f, 19f, 12f, 20.5f); curveTo(8f, 19f, 5f, 16f, 5f, 11.5f); lineTo(5f, 6.5f); close()
    }
    /** A closed padlock: a page reached over HTTPS (the browser's address pill). */
    val Lock = icon("lock") {
        moveTo(6f, 11f); lineTo(18f, 11f); lineTo(18f, 20f); lineTo(6f, 20f); close()
        moveTo(8.5f, 11f); lineTo(8.5f, 8f); arcTo(3.5f, 3.5f, 0f, false, true, 15.5f, 8f); lineTo(15.5f, 11f)
    }
    /** A box with an arrow leaving it: open in another app. */
    val OpenExternal = icon("open-external", autoMirror = true) {
        moveTo(13f, 4.5f); lineTo(19.5f, 4.5f); lineTo(19.5f, 11f)
        moveTo(19.5f, 4.5f); lineTo(11f, 13f)
        moveTo(17f, 14f); lineTo(17f, 19.5f); lineTo(4.5f, 19.5f); lineTo(4.5f, 7f); lineTo(10f, 7f)
    }
    val Server = icon("server") {
        moveTo(4f, 4.5f); lineTo(20f, 4.5f); lineTo(20f, 11f); lineTo(4f, 11f); close()
        moveTo(4f, 13f); lineTo(20f, 13f); lineTo(20f, 19.5f); lineTo(4f, 19.5f); close()
        moveTo(7.5f, 7.75f); lineTo(7.51f, 7.75f); moveTo(7.5f, 16.25f); lineTo(7.51f, 16.25f)
    }
    val Note = icon("note") {
        moveTo(5f, 4f); lineTo(19f, 4f); lineTo(19f, 20f); lineTo(5f, 20f); close()
        moveTo(8.5f, 9f); lineTo(15.5f, 9f); moveTo(8.5f, 12.5f); lineTo(15.5f, 12.5f); moveTo(8.5f, 16f); lineTo(12.5f, 16f)
    }
    val Mail = icon("mail") {
        moveTo(3.5f, 5.5f); lineTo(20.5f, 5.5f); lineTo(20.5f, 18.5f); lineTo(3.5f, 18.5f); close()
        moveTo(3.5f, 6.5f); lineTo(12f, 13f); lineTo(20.5f, 6.5f)
    }
    private val starPath: PathBuilder.() -> Unit = {
        moveTo(12f, 4f); lineTo(14.29f, 9.44f); lineTo(20.18f, 9.94f); lineTo(15.71f, 13.81f); lineTo(17.05f, 19.56f)
        lineTo(12f, 16.5f); lineTo(6.95f, 19.56f); lineTo(8.29f, 13.81f); lineTo(3.82f, 9.94f); lineTo(9.71f, 9.44f); close()
    }

    /** Not starred. */
    val Star = icon("star", block = starPath)

    /** Starred: the same star, filled. */
    val StarFilled: ImageVector = ImageVector.Builder("star-filled", 24.dp, 24.dp, 24f, 24f).path(
        fill = SolidColor(Color.Black), // design-exception: vector mask, Icon tints it
        stroke = SolidColor(Color.Black), // design-exception: vector mask, Icon tints it
        strokeLineWidth = 1.8f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
        pathBuilder = starPath,
    ).build()

    val Pin = icon("pin") {
        moveTo(9f, 4f); lineTo(15f, 4f); moveTo(10f, 4f); lineTo(10f, 10f); lineTo(7f, 14f); lineTo(17f, 14f); lineTo(14f, 10f); lineTo(14f, 4f)
        moveTo(12f, 14f); lineTo(12f, 20.5f)
    }

    // Chat: task budget, sharing, read aloud, editing a message and the request sent to the model.
    /** A dial with its needle: the task budget. */
    val Gauge = icon("gauge") {
        moveTo(4f, 16f); arcTo(8f, 8f, 0f, false, true, 20f, 16f); close()
        moveTo(12f, 16f); lineTo(15.5f, 10.5f)
    }
    val Share = icon("share") {
        moveTo(18f, 3f); arcTo(2.5f, 2.5f, 0f, true, true, 17.99f, 3f); close()
        moveTo(6f, 9.5f); arcTo(2.5f, 2.5f, 0f, true, true, 5.99f, 9.5f); close()
        moveTo(18f, 16f); arcTo(2.5f, 2.5f, 0f, true, true, 17.99f, 16f); close()
        moveTo(8.2f, 10.8f); lineTo(15.8f, 6.7f); moveTo(8.2f, 13.2f); lineTo(15.8f, 17.3f)
    }
    val Speaker = icon("speaker", autoMirror = true) {
        moveTo(4f, 9.5f); lineTo(7.5f, 9.5f); lineTo(12f, 5.5f); lineTo(12f, 18.5f); lineTo(7.5f, 14.5f); lineTo(4f, 14.5f); close()
        moveTo(15.5f, 9f); arcTo(4f, 4f, 0f, false, true, 15.5f, 15f)
        moveTo(18f, 6.5f); arcTo(7f, 7f, 0f, false, true, 18f, 17.5f)
    }
    /** A pencil: edit a message. */
    val Edit = icon("edit") {
        moveTo(4.5f, 19.5f); lineTo(5.5f, 15f); lineTo(15.5f, 5f); lineTo(19f, 8.5f); lineTo(9f, 18.5f); close()
        moveTo(13f, 7.5f); lineTo(16.5f, 11f)
    }
    /** Angle brackets: what was sent to the model. */
    val Code = icon("code") {
        moveTo(8.5f, 7f); lineTo(3.5f, 12f); lineTo(8.5f, 17f)
        moveTo(15.5f, 7f); lineTo(20.5f, 12f); lineTo(15.5f, 17f)
        moveTo(13.5f, 5f); lineTo(10.5f, 19f)
    }
    /** A slash in a rounded box: a saved prompt, the `/` that inserts one. */
    val Prompt = icon("prompt") {
        moveTo(7f, 4f); lineTo(17f, 4f); arcTo(3f, 3f, 0f, false, true, 20f, 7f); lineTo(20f, 17f); arcTo(3f, 3f, 0f, false, true, 17f, 20f)
        lineTo(7f, 20f); arcTo(3f, 3f, 0f, false, true, 4f, 17f); lineTo(4f, 7f); arcTo(3f, 3f, 0f, false, true, 7f, 4f); close()
        moveTo(14f, 8f); lineTo(10f, 16f)
    }
    /** Four corners pointing out: open full screen. */
    val Expand = icon("expand") {
        moveTo(4f, 9f); lineTo(4f, 4f); lineTo(9f, 4f)
        moveTo(15f, 4f); lineTo(20f, 4f); lineTo(20f, 9f)
        moveTo(20f, 15f); lineTo(20f, 20f); lineTo(15f, 20f)
        moveTo(9f, 20f); lineTo(4f, 20f); lineTo(4f, 15f)
    }
    /** A framed picture: photos, or share as an image. */
    val Image = icon("image") {
        moveTo(4f, 5f); lineTo(20f, 5f); lineTo(20f, 19f); lineTo(4f, 19f); close()
        moveTo(4f, 16f); lineTo(9f, 11f); lineTo(13f, 15f); lineTo(15.5f, 12.5f); lineTo(20f, 17f)
        moveTo(16f, 8.5f); arcTo(1.2f, 1.2f, 0f, true, true, 15.99f, 8.5f); close()
    }
    /** A rounded triangle with "!": something needs the user, or went wrong. */
    val Alert = icon("alert") {
        moveTo(12f, 4f); lineTo(21f, 19.5f); lineTo(3f, 19.5f); close()
        moveTo(12f, 10f); lineTo(12f, 14f); moveTo(12f, 16.75f); lineTo(12f, 16.76f)
    }
    /** A calendar page: dates, calendar entries. */
    /** A house: home automation. */
    val Home = icon("home") {
        moveTo(4f, 11f); lineTo(12f, 4f); lineTo(20f, 11f)
        moveTo(6.5f, 9f); lineTo(6.5f, 20f); lineTo(17.5f, 20f); lineTo(17.5f, 9f)
        moveTo(10f, 20f); lineTo(10f, 14.5f); lineTo(14f, 14.5f); lineTo(14f, 20f)
    }
    val Calendar = icon("calendar") {
        moveTo(5f, 6f); lineTo(19f, 6f); lineTo(19f, 20f); lineTo(5f, 20f); close()
        moveTo(5f, 10.5f); lineTo(19f, 10.5f)
        moveTo(9f, 3.5f); lineTo(9f, 7.5f); moveTo(15f, 3.5f); lineTo(15f, 7.5f)
    }
    /** A circle split light and dark: how Locus looks (Settings → Appearance). */
    val Contrast = icon("contrast") {
        moveTo(4f, 12f); arcTo(8f, 8f, 0f, true, true, 20f, 12f); arcTo(8f, 8f, 0f, true, true, 4f, 12f); close()
        moveTo(12f, 4f); lineTo(12f, 20f)
        moveTo(12f, 8f); lineTo(18.9f, 8f)
        moveTo(12f, 12f); lineTo(20f, 12f)
        moveTo(12f, 16f); lineTo(18.9f, 16f)
    }
    /** The sun on the horizon: something for the start of the day. */
    val Sunrise = icon("sunrise") {
        moveTo(3f, 18f); lineTo(21f, 18f)
        moveTo(7f, 18f); arcTo(5f, 5f, 0f, false, true, 17f, 18f)
        moveTo(12f, 5.5f); lineTo(12f, 8.5f)
        moveTo(5f, 9.5f); lineTo(7f, 11.5f); moveTo(19f, 9.5f); lineTo(17f, 11.5f)
    }
    /** Two chevrons and a bar: passed over on purpose, not a failure. */
    val Skip = icon("skip", autoMirror = true) {
        moveTo(5f, 7f); lineTo(10f, 12f); lineTo(5f, 17f)
        moveTo(11f, 7f); lineTo(16f, 12f); lineTo(11f, 17f)
        moveTo(19f, 7f); lineTo(19f, 17f)
    }
    /** A circle with a cross: it failed. */
    val Error = icon("error") {
        moveTo(12f, 3.5f); arcTo(8.5f, 8.5f, 0f, true, true, 11.99f, 3.5f); close()
        moveTo(9.25f, 9.25f); lineTo(14.75f, 14.75f); moveTo(14.75f, 9.25f); lineTo(9.25f, 14.75f)
    }
    /** A circle with "i": worth knowing, nothing to do. */
    val Info = icon("info") {
        moveTo(12f, 3.5f); arcTo(8.5f, 8.5f, 0f, true, true, 11.99f, 3.5f); close()
        moveTo(12f, 11f); lineTo(12f, 16.5f); moveTo(12f, 7.75f); lineTo(12f, 7.76f)
    }
    /** An open eye: show the hidden text (a password). */
    val Eye = icon("eye") {
        moveTo(2.5f, 12f); curveTo(4.8f, 7.5f, 8.2f, 5.5f, 12f, 5.5f); curveTo(15.8f, 5.5f, 19.2f, 7.5f, 21.5f, 12f)
        curveTo(19.2f, 16.5f, 15.8f, 18.5f, 12f, 18.5f); curveTo(8.2f, 18.5f, 4.8f, 16.5f, 2.5f, 12f); close()
        moveTo(15f, 12f); arcTo(3f, 3f, 0f, true, true, 9f, 12f); arcTo(3f, 3f, 0f, true, true, 15f, 12f)
    }
    /** A crosshair: point at one thing on a page (the browser's element picker). */
    val Target = icon("target") {
        moveTo(18f, 12f); arcTo(6f, 6f, 0f, true, true, 6f, 12f); arcTo(6f, 6f, 0f, true, true, 18f, 12f)
        moveTo(12f, 3f); lineTo(12f, 6f); moveTo(12f, 18f); lineTo(12f, 21f)
        moveTo(3f, 12f); lineTo(6f, 12f); moveTo(18f, 12f); lineTo(21f, 12f)
        moveTo(13f, 12f); arcTo(1f, 1f, 0f, true, true, 11f, 12f); arcTo(1f, 1f, 0f, true, true, 13f, 12f)
    }
    /** An eye struck through: hide the text again. */
    val EyeOff = icon("eye_off") {
        moveTo(2.5f, 12f); curveTo(4.8f, 7.5f, 8.2f, 5.5f, 12f, 5.5f); curveTo(15.8f, 5.5f, 19.2f, 7.5f, 21.5f, 12f)
        curveTo(19.2f, 16.5f, 15.8f, 18.5f, 12f, 18.5f); curveTo(8.2f, 18.5f, 4.8f, 16.5f, 2.5f, 12f); close()
        moveTo(15f, 12f); arcTo(3f, 3f, 0f, true, true, 9f, 12f); arcTo(3f, 3f, 0f, true, true, 15f, 12f)
        moveTo(4f, 4f); lineTo(20f, 20f)
    }
    /** A bell: a chat's notifications make a sound again. */
    val Bell = icon("bell") {
        moveTo(6f, 16.5f); lineTo(6f, 11f); arcTo(6f, 6f, 0f, false, true, 18f, 11f); lineTo(18f, 16.5f); lineTo(19.5f, 18f); lineTo(4.5f, 18f); close()
        moveTo(10f, 21f); lineTo(14f, 21f)
    }
    /** A bell struck through: a muted chat. */
    val BellOff = icon("bell_off") {
        moveTo(6f, 16.5f); lineTo(6f, 11f); arcTo(6f, 6f, 0f, false, true, 18f, 11f); lineTo(18f, 16.5f); lineTo(19.5f, 18f); lineTo(4.5f, 18f); close()
        moveTo(10f, 21f); lineTo(14f, 21f)
        moveTo(4f, 4f); lineTo(20f, 20f)
    }
    /** Two quotation marks: a passage quoted from a reply (docs/design/quote-reply.md). */
    val Quote = icon("quote") {
        moveTo(9.7f, 14.5f); arcTo(2.2f, 2.2f, 0f, true, true, 5.3f, 14.5f); arcTo(2.2f, 2.2f, 0f, true, true, 9.7f, 14.5f)
        moveTo(5.3f, 14.5f); curveTo(5.3f, 10.5f, 6.8f, 8f, 9.5f, 6.5f)
        moveTo(18.2f, 14.5f); arcTo(2.2f, 2.2f, 0f, true, true, 13.8f, 14.5f); arcTo(2.2f, 2.2f, 0f, true, true, 18.2f, 14.5f)
        moveTo(13.8f, 14.5f); curveTo(13.8f, 10.5f, 15.3f, 8f, 18f, 6.5f)
    }
}
