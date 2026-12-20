package dev.locus.core.model

/**
 * Whether a provider is an Azure OpenAI resource whose model is a deployment name: an OpenAI format (Chat Completions or
 * Responses) at exactly a resource's v1 address ([AzureEndpoint.parse]). The one test for everything Locus does
 * differently for Azure OpenAI: the editor's Azure fields ([ProviderPresets.editsAsAzure]), no model list in the
 * pickers (#670) and the window assumed when none is saved ([PlatformContextWindow], #671). Any other address on an
 * Azure host (Foundry's `/models` inference path, an `/openai` root, a Claude-format Foundry address) is a plain
 * provider: its list is fetched and it has no assumed window.
 */
object AzureOpenAi {
    fun matches(format: ApiFormat, baseUrl: String): Boolean {
        val openAi = format == ApiFormat.OPENAI_CHAT || format == ApiFormat.OPENAI_RESPONSES
        return openAi && baseUrl.isNotBlank() && AzureEndpoint.parse(baseUrl)?.baseUrl == baseUrl
    }

    fun matches(config: ProviderConfig): Boolean = matches(config.format, config.baseUrl)
}
