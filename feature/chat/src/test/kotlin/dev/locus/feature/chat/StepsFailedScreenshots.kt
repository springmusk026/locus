package dev.locus.feature.chat

import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.screenshot.OnScreen
import dev.locus.core.screenshot.PrivateComposable
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.feature.chat.Fx.msg
import org.junit.Test

/** A folded steps card whose summary row counts failed steps: the "N failed" text in the critical on-container shade (#720). */
class StepsFailedScreenshots : ScreenshotTest() {
    private val messages = listOf(
        msg("su1", Role.USER, Part.Text("Find this week's train times to Pokhara and save them")),
        msg(
            "sa1", Role.ASSISTANT,
            Fx.call("w1", "web_search", "query" to "Kathmandu Pokhara bus timetable"),
            Fx.call("f1", "fetch_url", "url" to "https://example.com/timetable"),
            Fx.call("f2", "fetch_url", "url" to "https://example.org/pokhara"),
        ),
        msg(
            "sx1", Role.TOOL,
            Fx.result("w1", "web_search", "1. Greenline timetable\n2. Pokhara buses"),
            Fx.result("f1", "fetch_url", "HTTP 404 Not Found", error = true),
            Fx.result("f2", "fetch_url", "HTTP 503 Service Unavailable", error = true),
        ),
        msg("sa2", Role.ASSISTANT, Part.Text("Two pages didn't load; saving what the search found."), Fx.call("p1", "write_file", "path" to "pokhara.md")),
        msg("sx2", Role.TOOL, Fx.result("p1", "write_file", "ok")),
    )

    private val steps = (groupSteps(transcriptItems(messages)).first { it is TranscriptRow.Steps } as TranscriptRow.Steps).steps

    @Test
    fun foldedWithFailures() = snap("steps-folded-failed", heightDp = 260) {
        OnScreen { PrivateComposable("dev.locus.feature.chat.ChatScreenKt", "StepsGroup", steps, null) }
    }
}
