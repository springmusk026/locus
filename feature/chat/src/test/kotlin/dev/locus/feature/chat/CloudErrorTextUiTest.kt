package dev.locus.feature.chat

import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.llm.LlmErrorText
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * #785: what Amazon Bedrock and Vertex AI refuse a Claude model for reads in English exactly as core writes it, and in
 * each translated language with the model, the region and the command in place.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CloudErrorTextUiTest {
    private fun resources(tag: String): Resources {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
        return context.createConfigurationContext(config).resources
    }

    private val profile = LlmErrorText(LlmErrorText.Kind.BEDROCK_PROFILE_NEEDED, listOf("anthropic.claude-opus-5-6"))
    private val retention = LlmErrorText(LlmErrorText.Kind.BEDROCK_DATA_RETENTION, listOf("global.anthropic.claude-fable-5-2", "eu-central-1", "aws bedrock put-account-data-retention --mode aws_review --region eu-central-1"))
    private val sharing = LlmErrorText(LlmErrorText.Kind.VERTEX_DATA_SHARING, listOf("claude-opus-5-6", "eu"))

    @Test
    fun theCloudRefusalsReadAsCoreWritesThem() {
        val english = resources("en-US")
        for (text in listOf(profile, retention, sharing)) assertEquals(text.english, llmErrorInWords(english, text), text.kind.name)
    }

    @Test
    fun eachLanguageKeepsTheModelRegionAndCommand() {
        for (tag in listOf("es", "pt", "zh-Hans", "ar")) {
            val r = resources(tag)
            val p = llmErrorInWords(r, profile)
            assertNotEquals(profile.english, p, tag)
            assertTrue("anthropic.claude-opus-5-6" in p && "global." in p && "us." in p, "$tag: $p")
            val d = llmErrorInWords(r, retention)
            assertNotEquals(retention.english, d, tag)
            assertTrue("global.anthropic.claude-fable-5-2" in d && "aws_review" in d && "30" in d && "Claude Opus 5.5" in d, "$tag: $d")
            assertTrue(d.endsWith("aws bedrock put-account-data-retention --mode aws_review --region eu-central-1"), "$tag: $d")
            val s = llmErrorInWords(r, sharing)
            assertNotEquals(sharing.english, s, tag)
            assertTrue("claude-opus-5-6" in s && "Anthropic" in s && "Model Garden" in s && "Claude Opus 5.5" in s, "$tag: $s")
            assertTrue(" eu " in s && "setPublisherModelConfig" in s && "dataSharingEnabledProvider" in s, "$tag: $s")
        }
    }
}
