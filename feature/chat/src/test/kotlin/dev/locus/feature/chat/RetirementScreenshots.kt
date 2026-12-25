package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import dev.locus.core.data.repository.ModelList
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.feature.chat.Fx.msg
import org.junit.Test
import java.time.Instant

/**
 * A chat on a model its maker retires (docs/design/model-retirements.md): the dock's banner before the day and after
 * it, and the model sheet's labels. Fixed times, so the renders don't change as the days pass.
 */
class RetirementScreenshots : ScreenshotTest() {
    private val config = ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-4o")
    private val openAi = chatProvider(config)
    private val before = Instant.parse("2026-12-22T00:00:00Z")
    private val after = Instant.parse("2027-01-14T00:00:00Z")

    private val items = transcriptItems(
        listOf(
            msg("u1", Role.USER, Part.Text("Summarise the release notes in three lines.")),
            msg("a1", Role.ASSISTANT, Part.Text("Checkout retries declined cards once.\nRefunds use the new payment API.\nThe build is 12% smaller.")),
        ),
    )

    private fun notice(at: Instant) = chatRetirementNotice("c", config, "gpt-4o", at, emptySet()) { dev.locus.core.model.ModelNames.display(it) }!!

    @Composable
    private fun Chat(at: Instant) = ChatScreen(
        state = Fx.state(items, provider = openAi).copy(controls = Fx.controls.copy(model = "gpt-4o", modelName = "GPT-4o")),
        onBack = {},
        onOpenBrowser = {},
        onSend = {},
        onStop = {},
        onAnswer = { _, _ -> },
        onDismissMessages = {},
        onResume = {},
        retirement = RetirementDock(notice(at), onSwitch = {}, onDismiss = {}),
    )

    @Test
    fun bannerBefore() = snap("chat-retirement-banner-before") { Chat(before) }

    @Test
    fun bannerAfter() = snap("chat-retirement-banner-after") { Chat(after) }

    /** No replacement named: "Switch model" opens the model sheet. */
    @Test
    fun bannerNoReplacement() = snap("chat-retirement-banner-no-replacement") {
        val qwen = ProviderConfig("q", "Qwen", ApiFormat.OPENAI_CHAT, "https://dashscope-intl.aliyuncs.com/compatible-mode/v1", "qwen3.5-plus")
        val notice = chatRetirementNotice("c", qwen, "qwen3.5-plus", Instant.parse("2026-12-25T00:00:00Z"), emptySet()) { dev.locus.core.model.ModelNames.display(it) }!!
        ChatScreen(
            state = Fx.state(items, provider = chatProvider(qwen)).copy(controls = Fx.controls.copy(model = "qwen3.5-plus", modelName = "Qwen3.5 Plus")),
            onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
            retirement = RetirementDock(notice, onSwitch = {}, onDismiss = {}),
        )
    }

    /** The sheet: the chat's model pinned as retiring, a switched-off one and one the catalogue marks deprecated. */
    @Test
    fun sheetLabels() = snap("sheet-model-retirement-labels", heightDp = 1200) {
        val lists = mapOf(
            "o" to ModelList.Loaded(
                listOf(
                    RemoteModel("gpt-4o", "GPT-4o", contextWindow = 128_000, tools = true),
                    RemoteModel("gpt-5", "GPT-5", contextWindow = 400_000, tools = true),
                    RemoteModel("gpt-6-luna", "GPT-6 Luna", contextWindow = 400_000, tools = true),
                ),
            ),
        )
        val s = Fx.settings.copy(
            provider = openAi,
            providers = listOf(openAi),
            controls = Fx.controls.copy(model = "gpt-4o"),
            picker = Fx.picker.copy(lists = lists, favorites = emptyList(), recents = emptyList(), retirementsAt = before),
        )
        ModelSheet(s, onPick = { _, _ -> }, onOpen = {}, onToggleFavorite = {}, onDismiss = {}, onEffort = {})
    }
}
