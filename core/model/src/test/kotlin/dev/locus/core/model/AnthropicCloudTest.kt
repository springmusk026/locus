package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnthropicCloudTest {
    @Test
    fun `addresses round-trip through parse`() {
        val b = AnthropicCloud.Bedrock("us-west-2")
        assertEquals("https://bedrock-mantle.us-west-2.api.aws/anthropic", b.baseUrl)
        assertEquals(b, AnthropicCloud.parse(b.baseUrl))
        listOf("global", "us", "eu", "europe-west1").forEach { loc ->
            val v = AnthropicCloud.Vertex("my-project", loc)
            assertEquals(v, AnthropicCloud.parse(v.baseUrl), loc)
        }
        assertEquals("https://aiplatform.eu.rep.googleapis.com/v1/projects/p-1234/locations/eu/publishers/anthropic/models", AnthropicCloud.Vertex("p-1234", "eu").baseUrl)
    }

    @Test
    fun `other hosts and lookalikes aren't cloud addresses`() {
        listOf(
            "https://api.anthropic.com",
            "http://bedrock-mantle.us-east-1.api.aws/anthropic",
            "https://bedrock-mantle.us-east-1.api.aws.example.com/anthropic",
            "https://bedrock-mantle.us-east-1.api.aws/other",
            "https://evil.example/v1/projects/my-project/locations/global/publishers/anthropic/models",
            "https://us-east5-aiplatform.googleapis.com/v1/projects/my-project/locations/global/publishers/anthropic/models",
            "https://aiplatform.googleapis.com/v1/projects/my-project/locations/global/publishers/anthropic/models?x=1",
        ).forEach { assertNull(AnthropicCloud.parse(it), it) }
    }

    @Test
    fun `platform model ids map to the Claude API's`() {
        assertEquals("claude-opus-5-5", AnthropicCloud.canonicalModel("anthropic.claude-opus-5-5"))
        assertEquals("claude-opus-4-8", AnthropicCloud.canonicalModel("us.anthropic.claude-opus-4-8"))
        assertEquals("claude-opus-4-8", AnthropicCloud.canonicalModel("global.anthropic.claude-opus-4-8"))
        assertEquals("claude-haiku-4-5-20251001", AnthropicCloud.canonicalModel("claude-haiku-4-5@20251001"))
        assertEquals("claude-sonnet-5", AnthropicCloud.canonicalModel("claude-sonnet-5"))
    }

    @Test
    fun `forms validate their fields`() {
        assertEquals(BedrockForm.Problem.EMPTY, BedrockForm("").problem)
        assertEquals(BedrockForm.Problem.INVALID, BedrockForm("virginia").problem)
        assertTrue(BedrockForm("ap-southeast-4").valid)
        assertEquals("", BedrockForm("nope").baseUrl)
        assertEquals(BedrockForm("eu-west-1"), BedrockForm.of("https://bedrock-mantle.eu-west-1.api.aws/anthropic"))

        assertEquals(VertexForm.Problem.EMPTY, VertexForm("").projectProblem)
        assertEquals(VertexForm.Problem.INVALID, VertexForm("My_Project").projectProblem)
        assertEquals(VertexForm.Problem.INVALID, VertexForm("my-project", "mars").locationProblem)
        assertTrue(VertexForm("my-project").valid)
        assertEquals("global", VertexForm.of("").location)
        assertEquals(VertexForm("my-project", "us-east5"), VertexForm.of(AnthropicCloud.Vertex("my-project", "us-east5").baseUrl))
    }

    @Test
    fun `presets edit with the cloud fields`() {
        val preset = ProviderConfig("n", ProviderPresets.BEDROCK, ApiFormat.ANTHROPIC_MESSAGES, "", "anthropic.claude-opus-5-5")
        assertEquals(CloudKind.BEDROCK, ProviderPresets.editsAsCloud(preset, isNew = true))
        assertNull(ProviderPresets.editsAsCloud(preset, isNew = false))
        val saved = preset.copy(name = "Work AWS", baseUrl = AnthropicCloud.Vertex("my-project", "global").baseUrl)
        assertEquals(CloudKind.VERTEX, ProviderPresets.editsAsCloud(saved, isNew = false))
        assertNull(ProviderPresets.editsAsCloud(preset.copy(name = "Anthropic", baseUrl = "https://api.anthropic.com"), isNew = false))
        assertTrue(ProviderPresets.all.any { it.name == ProviderPresets.VERTEX && it.requiresKey })
    }

    @Test
    fun `cloud secrets`() {
        val keys = CloudSecrets.awsKeys(" AKIDFAKE ", "fake-secret", "")
        assertEquals("""{"accessKeyId":"AKIDFAKE","secretAccessKey":"fake-secret"}""", keys)
        assertTrue(CloudSecrets.isAwsKeys(keys))
        assertFalse(CloudSecrets.isAwsKeys("ABSKfakebedrockkey"))
        assertNull(CloudSecrets.vertexKeyProblem("ya29.fake-token"))
        assertEquals(CloudSecrets.VertexKeyProblem.NOT_JSON, CloudSecrets.vertexKeyProblem("{nope"))
        assertEquals(CloudSecrets.VertexKeyProblem.NOT_SERVICE_ACCOUNT, CloudSecrets.vertexKeyProblem("""{"type":"authorized_user"}"""))
        assertEquals(CloudSecrets.VertexKeyProblem.INCOMPLETE, CloudSecrets.vertexKeyProblem("""{"type":"service_account","client_email":"a@b"}"""))
        val sa = """{"type":"service_account","project_id":"my-project","client_email":"a@b","private_key":"-----BEGIN PRIVATE KEY-----\nfake\n-----END PRIVATE KEY-----\n"}"""
        assertNull(CloudSecrets.vertexKeyProblem(sa))
        assertEquals("my-project", CloudSecrets.serviceAccountProject(sa))
    }
}

class CloudFormTest {
    @Test
    fun `the cloud form stores the address of its kind`() {
        val bedrock = CloudForm(CloudKind.BEDROCK, region = "us-east-1")
        assertEquals("https://bedrock-mantle.us-east-1.api.aws/anthropic", bedrock.baseUrl)
        assertTrue(bedrock.valid && bedrock.credentialOk("{nope"))
        val vertex = CloudForm(CloudKind.VERTEX, project = "my-project")
        assertEquals(AnthropicCloud.Vertex("my-project", "global").baseUrl, vertex.baseUrl)
        assertFalse(vertex.credentialOk("{nope"))
        assertTrue(vertex.credentialOk("ya29.fake"))
        assertEquals(vertex, CloudForm.of(CloudKind.VERTEX, vertex.baseUrl))
        assertEquals(bedrock, CloudForm.of(CloudKind.BEDROCK, bedrock.baseUrl))
        assertFalse(CloudForm(CloudKind.BEDROCK).valid)
        assertEquals("", CloudForm(CloudKind.VERTEX, project = "x").baseUrl)
    }
}

class CloudEffortDefaultTest {
    @Test
    fun `a Bedrock id gets its Claude model's default effort`() {
        assertEquals(Effort.MEDIUM, Effort.modelDefault(ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Bedrock("us-east-1").baseUrl, "anthropic.claude-opus-5-5"))
        assertEquals(Effort.HIGH, Effort.modelDefault(ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Bedrock("us-east-1").baseUrl, "anthropic.claude-opus-4-8"))
    }
}
