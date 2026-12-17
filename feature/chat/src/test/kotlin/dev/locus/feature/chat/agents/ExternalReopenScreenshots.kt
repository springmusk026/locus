package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpSessionInfo
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/** Opening an agent chat again (docs/design/external-agents.md, "Reopening a chat"): the quiet start and earlier messages loading. */
class ExternalReopenScreenshots : ScreenshotTest() {
    private val two = listOf(Variant.Light360, Variant.Dark360)
    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val phone = ExternalChatHeader("Port the API routes to Hono", claude, ExternalWhere.Phone("projects/garden-app"))
    private val saved = ExternalTranscript(
        items = listOf(
            ExternalItem.User("u0", "Move the API in src/api from Express to Hono, keep the tests green", 0),
            ExternalItem.Agent("a1", "Done: the app runs on **Hono** and the 14 routes pass their tests."),
        ),
        next = 2,
    )
    private val starting = ExternalPhase.Connecting(ExternalPhase.Connecting.Step.HANDSHAKE)

    @Test
    fun startingWithTranscript() = snap("external-reopen-starting", variants = two) {
        // The saved chat shows while the agent starts; the box takes a message meanwhile.
        ExternalChatScreen(phone, true, ExternalChatState(phase = starting, transcript = saved), emptyMap(), null, ExternalChatActions(), initialText = "Now add rate limiting")
    }

    @Test
    fun loadingEarlier() = snap("external-reopen-earlier", variants = two + Variant.Font200) {
        val loading = ExternalPhase.Connecting(ExternalPhase.Connecting.Step.HISTORY)
        ExternalChatScreen(phone, true, ExternalChatState(phase = loading, earlier = true), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun earlierWaiting() = snap("external-reopen-earlier-failed", variants = two) {
        val failed = ExternalPhase.Offline(ExternalProblem.Exited(1, "Error: session not found"))
        ExternalChatScreen(phone, true, ExternalChatState(phase = failed, earlier = true), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun resumedWithoutHistory() = snap("external-reopen-no-history", variants = two) {
        val note = ExternalTranscript().notice(ExternalItem.Notice.Kind.RESUMED_WITHOUT_HISTORY)
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = note), emptyMap(), null, ExternalChatActions())
    }

    private val list = listOf(
        AcpSessionInfo("s1", "/workspace/projects/garden-app", "Port the API routes to Hono", "2026-12-07T10:00:00Z"),
        AcpSessionInfo("s2", "/workspace/projects/garden-app", "Why is the build slow?", "2026-12-05T16:30:00Z"),
    )

    @Test
    fun sessionsRefreshing() = snap("external-sessions-refreshing", variants = two + Variant.Font200) {
        SessionsSheet("Claude Code", SessionsUi.Loaded(list, next = null, refreshing = true), onOpen = {}, onMore = {}, onRetry = {}, onDismiss = {})
    }

    @Test
    fun sessionsRefreshFailed() = snap("external-sessions-refresh-failed", variants = two) {
        SessionsSheet("Claude Code", SessionsUi.Loaded(list, next = null, refreshFailed = true), onOpen = {}, onMore = {}, onRetry = {}, onDismiss = {})
    }

    @Test
    fun sessionsDeletable() = snap("external-sessions-deletable", variants = two + Variant.Font200) {
        SessionsSheet("Claude Code", SessionsUi.Loaded(list, next = null), onOpen = {}, onMore = {}, onRetry = {}, onDismiss = {}, onDelete = {})
    }

    @Test
    fun sessionsDeleteAsked() = snap("external-sessions-delete-asked", variants = two) {
        SessionsSheet("Claude Code", SessionsUi.Loaded(list, next = null), onOpen = {}, onMore = {}, onRetry = {}, onDismiss = {}, onDelete = {}, deleteAsking = "s2")
    }

    @Test
    fun sessionsDeleting() = snap("external-sessions-deleting", variants = two) {
        val busy = SessionsUi.Loaded(list, next = null, deletion = SessionsUi.Deletion("s2", busy = true))
        SessionsSheet("Claude Code", busy, onOpen = {}, onMore = {}, onRetry = {}, onDismiss = {}, onDelete = {}, deleteAsking = "s2")
    }

    @Test
    fun sessionsDeleteFailed() = snap("external-sessions-delete-failed", variants = two + Variant.Font200) {
        val refused = SessionsUi.Loaded(list, next = null, deletion = SessionsUi.Deletion("s2", busy = false, error = "Session is in use by another client"))
        SessionsSheet("Claude Code", refused, onOpen = {}, onMore = {}, onRetry = {}, onDismiss = {}, onDelete = {}, deleteAsking = "s2")
    }
}
