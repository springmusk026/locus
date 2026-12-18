package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AzureEndpointTest {
    private val v1 = "https://my-res.openai.azure.com/openai/v1"

    @Test
    fun `a bare resource name becomes its v1 address`() {
        assertEquals(AzureEndpoint(v1), AzureEndpoint.parse("my-res"))
        assertEquals(AzureEndpoint(v1), AzureEndpoint.parse("  My-Res \n"))
        assertEquals(AzureEndpoint("https://ab.openai.azure.com/openai/v1"), AzureEndpoint.parse("ab"))
        val longest = "a".repeat(64)
        assertEquals("https://$longest.openai.azure.com/openai/v1", AzureEndpoint.parse(longest)?.baseUrl)
    }

    @Test
    fun `resource names outside Azure's rules are refused`() {
        listOf("a", "a".repeat(65), "-res", "res-", "my_res", "my res", "rés").forEach { assertNull(AzureEndpoint.parse(it), it) }
    }

    @Test
    fun `endpoint urls in every documented form become the v1 address`() {
        listOf(
            "https://my-res.openai.azure.com",
            "https://my-res.openai.azure.com/",
            "https://my-res.openai.azure.com/openai",
            "https://my-res.openai.azure.com/openai/v1",
            "https://my-res.openai.azure.com/openai/v1/",
            "https://my-res.openai.azure.com/openai/v1/chat/completions",
            "https://my-res.openai.azure.com/openai/v1/responses",
            "https://MY-RES.OpenAI.Azure.com/openai/v1",
            "https://my-res.openai.azure.com:443/openai/v1",
            "https://my-res.openai.azure.com/openai/v1?api-version=preview",
            "my-res.openai.azure.com/openai/v1",
        ).forEach { assertEquals(AzureEndpoint(v1), AzureEndpoint.parse(it), it) }
        assertEquals(AzureEndpoint("https://my-res.services.ai.azure.com/openai/v1"), AzureEndpoint.parse("https://my-res.services.ai.azure.com/openai/v1/"))
        assertEquals(AzureEndpoint("https://my-res.cognitiveservices.azure.com/openai/v1"), AzureEndpoint.parse("https://my-res.cognitiveservices.azure.com"))
    }

    @Test
    fun `a legacy deployment url becomes the v1 address and names its deployment`() {
        val legacy = "https://my-res.openai.azure.com/openai/deployments/gpt-5-mini/chat/completions?api-version=2024-10-21"
        assertEquals(AzureEndpoint(v1, "gpt-5-mini"), AzureEndpoint.parse(legacy))
        assertEquals(AzureEndpoint(v1, "my.dep_1"), AzureEndpoint.parse("https://my-res.openai.azure.com/openai/deployments/my.dep_1"))
        assertEquals(AzureEndpoint(v1, "gpt4o"), AzureEndpoint.parse("https://my-res.openai.azure.com/openai/deployments/gpt4o/"))
        assertEquals(
            AzureEndpoint("https://r1.cognitiveservices.azure.com/openai/v1", "chat"),
            AzureEndpoint.parse("https://r1.cognitiveservices.azure.com/openai/deployments/chat/chat/completions?api-version=2025-01-01-preview"),
        )
        // A deployment name with characters a deployment can't have.
        assertNull(AzureEndpoint.parse("https://my-res.openai.azure.com/openai/deployments/a%20b/chat/completions"))
    }

    @Test
    fun `http, other hosts, ports, logins and unknown paths are refused`() {
        listOf(
            "http://my-res.openai.azure.com/openai/v1",
            "https://api.openai.com/v1",
            "https://openai.azure.com/openai/v1",
            "https://my-res.openai.azure.com.evil.com/openai/v1",
            "https://evil.com/my-res.openai.azure.com",
            "https://my-res.openai.azure.com:8443/openai/v1",
            "https://user:pass@my-res.openai.azure.com/openai/v1",
            "https://my-res.openai.azure.com/v1",
            "https://my-res.openai.azure.com/openai/v2",
            "https://my-res.openai.azure.com/openai/v1/files",
            "ftp://my-res.openai.azure.com",
            "",
            "   ",
            "https://my res.openai.azure.com",
        ).forEach { assertNull(AzureEndpoint.parse(it), it) }
    }

    @Test
    fun `isAzure names Azure resources over https only`() {
        assertTrue(AzureEndpoint.isAzure(v1))
        assertTrue(AzureEndpoint.isAzure("https://x1.services.ai.azure.com/openai/v1"))
        assertTrue(AzureEndpoint.isAzure("https://x1.cognitiveservices.azure.com/openai/v1"))
        assertFalse(AzureEndpoint.isAzure("http://my-res.openai.azure.com/openai/v1"))
        assertFalse(AzureEndpoint.isAzure("https://api.openai.com/v1"))
        assertFalse(AzureEndpoint.isAzure("https://openrouter.ai/api/v1"))
        assertFalse(AzureEndpoint.isAzure("my-res.openai.azure.com"))
        assertFalse(AzureEndpoint.isAzure(""))
        assertFalse(AzureEndpoint.isAzure("https://azure.com.evil.example/openai.azure.com"))
    }

    @Test
    fun `the field problem says what is wrong`() {
        assertEquals(AzureEndpoint.Problem.EMPTY, AzureEndpoint.problem(" "))
        assertEquals(AzureEndpoint.Problem.NOT_HTTPS, AzureEndpoint.problem("http://my-res.openai.azure.com"))
        assertEquals(AzureEndpoint.Problem.NOT_AZURE, AzureEndpoint.problem("https://api.openai.com/v1"))
        assertEquals(AzureEndpoint.Problem.NOT_AZURE, AzureEndpoint.problem("my_res"))
        assertNull(AzureEndpoint.problem("my-res"))
    }

    @Test
    fun `the form fills both fields from a pasted legacy url and checks the deployment`() {
        val empty = AzureForm("", "")
        assertFalse(empty.valid)
        assertEquals(AzureEndpoint.Problem.EMPTY, empty.endpointProblem)
        assertEquals(AzureForm.DeploymentProblem.EMPTY, empty.deploymentProblem)

        val pasted = empty.withEndpoint("https://my-res.openai.azure.com/openai/deployments/gpt-5-mini/chat/completions?api-version=2024-10-21")
        assertEquals(AzureForm(v1, "gpt-5-mini"), pasted)
        assertTrue(pasted.valid)
        assertEquals(v1, pasted.baseUrl)

        // Typing a name keeps the deployment typed so far.
        val typed = AzureForm("", "chat").withEndpoint("my-res")
        assertEquals(AzureForm("my-res", "chat"), typed)
        assertEquals(v1, typed.baseUrl)
        assertTrue(typed.valid)

        assertEquals(AzureForm.DeploymentProblem.INVALID, typed.copy(deployment = "has space").deploymentProblem)
        assertEquals("", AzureForm("https://api.openai.com/v1", "x").baseUrl)
    }

    @Test
    fun `the Azure preset is an OpenAI-compatible one after Gemini that needs a key`() {
        val names = ProviderPresets.all.map { it.name }
        assertEquals(names.indexOf("Google Gemini") + 1, names.indexOf(ProviderPresets.AZURE))
        val azure = ProviderPresets.all.single { it.name == ProviderPresets.AZURE }
        assertEquals(ApiFormat.OPENAI_CHAT, azure.format)
        assertTrue(azure.requiresKey)
        val new = ProviderConfig("n", azure.name, azure.format, azure.baseUrl, azure.model)
        assertTrue(ProviderPresets.editsAsAzure(new, isNew = true))
        assertFalse(ProviderPresets.editsAsAzure(new, isNew = false))
        assertTrue(ProviderPresets.editsAsAzure(new.copy(name = "Work", baseUrl = v1), isNew = false))
        assertTrue(ProviderPresets.editsAsAzure(new.copy(format = ApiFormat.OPENAI_RESPONSES, baseUrl = v1), isNew = false))
        assertFalse(ProviderPresets.editsAsAzure(new.copy(format = ApiFormat.ANTHROPIC_MESSAGES, baseUrl = v1), isNew = false))
        assertFalse(ProviderPresets.editsAsAzure(new.copy(name = "Custom"), isNew = true))
    }

    @Test
    fun `a saved provider on an Azure host but not at a v1 address keeps the plain address field, so it stays savable`() {
        val foundry = ProviderConfig("f", "Foundry", ApiFormat.OPENAI_CHAT, "https://x1.services.ai.azure.com/models", "phi-5")
        // The Azure fields would refuse this address (NOT_AZURE) and keep Save off; the plain field takes it as it is.
        assertNull(AzureEndpoint.parse(foundry.baseUrl))
        assertFalse(ProviderPresets.editsAsAzure(foundry, isNew = false))
        // A parseable older form would be rewritten by the fields while the stored address stayed: plain field too.
        assertFalse(ProviderPresets.editsAsAzure(foundry.copy(baseUrl = "https://x1.openai.azure.com/openai"), isNew = false))
        assertFalse(ProviderPresets.editsAsAzure(foundry.copy(baseUrl = "https://x1.openai.azure.com/openai/v1/"), isNew = false))
        // Exactly the v1 address: the Azure fields, already valid.
        val v1Saved = foundry.copy(baseUrl = "https://x1.openai.azure.com/openai/v1", model = "dep")
        assertTrue(ProviderPresets.editsAsAzure(v1Saved, isNew = false))
        assertTrue(AzureForm(v1Saved.baseUrl, v1Saved.model).valid)
        assertEquals(v1Saved.baseUrl, AzureForm(v1Saved.baseUrl, v1Saved.model).baseUrl)
    }
}
