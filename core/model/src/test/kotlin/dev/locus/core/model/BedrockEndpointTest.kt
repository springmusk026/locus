package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #785: on Bedrock each request goes where its model is served. Claude Opus 5.6, Sonnet 5.6, Fable 5.2 and Mythos 5.2
 * are on bedrock-runtime only (AWS's model endpoint availability page, read 2026-12-23); every other model stays on
 * bedrock-mantle, the address the provider stores.
 */
class BedrockEndpointTest {
    private val bedrock = AnthropicCloud.Bedrock("us-east-1")

    @Test
    fun `the runtime-only models go to bedrock-runtime, with any prefix`() {
        val ids = listOf(
            "anthropic.claude-opus-5-6", "global.anthropic.claude-opus-5-6", "us.anthropic.claude-sonnet-5-6", "in.anthropic.claude-sonnet-5-6",
            "global.anthropic.claude-fable-5-2", "us.anthropic.claude-mythos-5-2", " GLOBAL.anthropic.claude-opus-5-6 ",
            "global.anthropic.claude-opus-5-6-v1:0", "us.anthropic.claude-sonnet-5-6-v1",
            "arn:aws:bedrock:us-east-1:111122223333:inference-profile/global.anthropic.claude-opus-5-6",
        )
        ids.forEach { id ->
            val e = bedrock.endpoint(id)
            assertEquals(AnthropicCloud.BedrockEndpoint("bedrock-runtime.us-east-1.amazonaws.com", "bedrock", runtime = true), e, id)
            assertEquals("https://bedrock-runtime.us-east-1.amazonaws.com/anthropic/v1/messages", e.url, id)
        }
    }

    @Test
    fun `every other model stays on the stored mantle address`() {
        val ids = listOf(
            "anthropic.claude-opus-5-5", "us.anthropic.claude-opus-5-5", "anthropic.claude-fable-5-1", "anthropic.claude-haiku-4-5",
            "anthropic.claude-opus-5-6-preview", "anthropic.claude-sonnet-5-60", "claude-next-9",
            "anthropic.claude-opus-5-5-v1:0", "arn:aws:bedrock:us-east-1:111122223333:inference-profile/us.anthropic.claude-opus-5-5",
        )
        ids.forEach { id ->
            val e = bedrock.endpoint(id)
            assertEquals(AnthropicCloud.BedrockEndpoint("bedrock-mantle.us-east-1.api.aws", "bedrock-mantle", runtime = false), e, id)
            // The URL mantle requests always went to.
            assertEquals("${bedrock.baseUrl}/v1/messages", e.url, id)
        }
        // The stored address is still mantle's, and still parses.
        assertEquals(bedrock, AnthropicCloud.parse("https://bedrock-mantle.us-east-1.api.aws/anthropic"))
    }

    @Test
    fun `the in prefix is a cross-region profile, for capabilities and names`() {
        assertEquals("claude-sonnet-5-6", AnthropicCloud.canonicalModel("in.anthropic.claude-sonnet-5-6"))
        assertEquals(1_000_000, AnthropicCloud.documentedContextWindow("in.anthropic.claude-sonnet-5-6"))
        assertEquals(ModelNames.display("anthropic.claude-sonnet-5-6"), ModelNames.display("in.anthropic.claude-sonnet-5-6"))
    }

    @Test
    fun `Bedrock lists Opus 5_6, Sonnet 5_6 and Fable 5_2 with global, after the models served on mantle`() {
        val added = listOf("global.anthropic.claude-opus-5-6", "global.anthropic.claude-sonnet-5-6", "global.anthropic.claude-fable-5-2")
        assertEquals(added, AnthropicCloud.BEDROCK_MODELS.takeLast(3))
        added.forEach { assertTrue(bedrock.endpoint(it).runtime, it) }
        assertFalse(AnthropicCloud.BEDROCK_MODELS.any { "mythos" in it })
        // The list still starts where it did, and a new Bedrock provider still starts on Opus 5.5.
        assertEquals("anthropic.claude-fable-5-1", AnthropicCloud.BEDROCK_MODELS.first())
        assertEquals("anthropic.claude-opus-5-5", ProviderPresets.all.single { it.name == ProviderPresets.BEDROCK }.model)
    }
}
