package dev.locus.feature.chat

import dev.locus.core.agent.home.LearnedProfile
import dev.locus.core.agent.home.NotedSave
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.screenshot.OnScreen
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import dev.locus.feature.chat.Fx.msg
import org.junit.Test

/** The "Noted" row under a reply that saved to memory or the profile (docs/design/learning.md): in the chat, and each state. */
class NotedScreenshots : ScreenshotTest() {
    private val items = transcriptItems(
        listOf(
            msg("u1", Role.USER, Part.Text("I'm vegetarian, and please use metric units from now on. What's a quick dinner for two?")),
            msg(
                "a1", Role.ASSISTANT,
                Fx.call("m1", "memory_save", "topic" to "learned profile", "summary" to "Vegetarian", "content" to "- Vegetarian"),
                Fx.call("m2", "memory_save", "topic" to "units", "summary" to "Prefers metric units", "content" to "Metric units."),
            ),
            msg(
                "r1", Role.TOOL,
                Fx.result("m1", "memory_save", "Saved to the profile."),
                Fx.result("m2", "memory_save", "Saved 'units'."),
            ),
            msg("a2", Role.ASSISTANT, Part.Text("Chickpea and spinach curry: 400 g chickpeas, 200 g spinach, a 400 ml tin of coconut milk. About 25 minutes.")),
        ),
    )

    @Test
    fun inChat() = snap("chat-noted") {
        ChatScreen(
            state = Fx.state(items, title = "Quick dinner"),
            onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
            onVoiceMode = {},
        )
    }

    @Test
    fun states() = snap("chat-noted-states", variants = listOf(Variant.Light360, Variant.Dark411, Variant.Font200)) {
        val profile = NotedSave("a", LearnedProfile.SLUG, "Vegetarian", profile = true)
        val note = NotedSave("b", "units", "Prefers metric units", profile = false)
        val long = NotedSave("c", "garden", "Waters the tomatoes every other evening and keeps the hose by the shed door", profile = false)
        val actions = NotedActions(status = mapOf("a" to NotedStatus.Undoable, "b" to NotedStatus.Kept, "c" to NotedStatus.Undone))
        OnScreen {
            NotedRows(ChatItem.Noted("n", listOf(profile, note, long)), actions)
        }
    }
}
