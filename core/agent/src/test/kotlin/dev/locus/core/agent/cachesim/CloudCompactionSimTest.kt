package dev.locus.core.agent.cachesim

import dev.locus.core.llm.AnthropicChatModel
import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelPrice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Claude on Bedrock or Vertex compacts on the phone, never on the server (#326): the simulator prices it that way. */
class CloudCompactionSimTest {
    private val bedrock = AnthropicCloud.Bedrock("us-east-1").baseUrl
    private val vertex = AnthropicCloud.Vertex("my-project-123", "global").baseUrl

    /** A chat that grows past 60K tokens, at [baseUrl], with who compacts left to the simulator. */
    private fun chat(model: String, baseUrl: String): SimSequence {
        val steps = buildList {
            add(SimStep(0, 5_000, 2_000, 2_000, emptyList(), 500, startsTurn = true))
            for (i in 1 until 10) add(SimStep(i * 10_000L, i * 10_000L + 5_000, 9_000, 0, listOf(SimToolResult(30_000)), 500))
        }
        return SimSequence(
            "chat", model, ApiFormat.ANTHROPIC_MESSAGES, ModelPrice(4.0, 20.0, 0.2, 5.0), 1_000_000, 5_000, steps,
            CachePolicy(label = "today", compactionLimitTokens = 40_000), baseUrl = baseUrl,
        )
    }

    @Test
    fun `who compacts follows the address`() {
        assertEquals(CompactionKind.SERVER, CachePolicy.defaultCompaction(ApiFormat.ANTHROPIC_MESSAGES, "claude-opus-5-5", AnthropicChatModel.DEFAULT_BASE_URL))
        assertEquals(CompactionKind.LOCUS, CachePolicy.defaultCompaction(ApiFormat.ANTHROPIC_MESSAGES, "anthropic.claude-opus-5-5", bedrock))
        assertEquals(CompactionKind.LOCUS, CachePolicy.defaultCompaction(ApiFormat.ANTHROPIC_MESSAGES, "claude-opus-5-5", vertex))
        assertEquals(CompactionKind.LOCUS, CachePolicy.today(ApiFormat.ANTHROPIC_MESSAGES, "claude-opus-5-5", baseUrl = vertex).compaction)
    }

    @Test
    fun `the simulator compacts on Anthropic's server only for Anthropic's own API`() {
        val firstParty = CacheSimulator.run(chat("claude-opus-5-5", AnthropicChatModel.DEFAULT_BASE_URL), CachePolicy(label = "p", compactionLimitTokens = 40_000))
        assertTrue(firstParty.requests.any { it.serverCompactionCost != null }, "first party: a server-side compaction")
        assertTrue(firstParty.requests.none { it.kind == SimKind.SUMMARY })

        for ((model, url) in listOf("claude-opus-5-5" to vertex, "anthropic.claude-opus-5-5" to bedrock)) {
            val run = CacheSimulator.run(chat(model, url), CachePolicy(label = "p", compactionLimitTokens = 40_000))
            assertTrue(run.requests.none { it.serverCompactionCost != null }, "$url: no server-side compaction")
            assertTrue(run.requests.any { it.kind == SimKind.SUMMARY }, "$url: Locus's own summary instead")
            // Asking for server compaction explicitly says it isn't offered there.
            val asked = CacheSimulator.run(chat(model, url), CachePolicy(label = "p", compaction = CompactionKind.SERVER, compactionLimitTokens = 40_000))
            assertTrue(asked.notes.any { "Server-side compaction isn't offered" in it }, asked.notes.toString())
            assertTrue(asked.requests.none { it.serverCompactionCost != null })
        }
    }

    @Test
    fun `a recorded chat keeps its provider's address`() {
        val seq = RecordedChats.sequenceOf("chat", emptyList(), "claude-opus-5-5", ApiFormat.ANTHROPIC_MESSAGES, ModelPrice(4.0, 20.0, 0.2), baseUrl = vertex)
        assertEquals(vertex, seq.baseUrl)
        assertEquals(CompactionKind.LOCUS, seq.recordedPolicy.compaction)
        assertEquals(CompactionKind.SERVER, RecordedChats.sequenceOf("chat", emptyList(), "claude-opus-5-5", ApiFormat.ANTHROPIC_MESSAGES, ModelPrice(4.0, 20.0, 0.2)).recordedPolicy.compaction)
    }
}
