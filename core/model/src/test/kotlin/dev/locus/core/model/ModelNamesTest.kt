package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The one model-name formatter every screen uses: never "gguf", never a raw `gguf:` id. */
class ModelNamesTest {
    @Test
    fun `a GGUF id is shortened to its tidied name, not to gguf`() {
        assertEquals("Qwen3.5 0.8B", ModelNames.short("gguf:qwen3.5-0.8b-q4_k_m"))
        assertEquals("Gemma 3 1B it", ModelNames.short("gguf:gemma-3-1b-it-q8_0"))
        assertEquals("Llama 3.2 3B instruct", ModelNames.short(" gguf:llama-3.2-3b-instruct-q4_k_m "))
        // A slug the import couldn't name still reads as itself.
        assertEquals("Model", ModelNames.short("gguf:model"))
    }

    @Test
    fun `hosted ids are shortened as before`() {
        assertEquals("claude-sonnet-5-5", ModelNames.short("anthropic/claude-sonnet-5-5-20260301"))
        assertEquals("llama3.2", ModelNames.short("llama3.2:latest"), "an Ollama tag is still dropped")
        assertEquals("gpt-5", ModelNames.short("openai/gpt-5"))
        assertEquals("gemma-4-e2b", ModelNames.short("gemma-4-e2b"))
    }

    @Test
    fun `the exact id is offered only when the short name differs`() {
        // A GGUF id is a local slug: never on screen, only in a copied report.
        assertNull(ModelNames.idIfDifferent("gguf:qwen3.5-0.8b-q4_k_m"))
        assertEquals("gguf:qwen3.5-0.8b-q4_k_m", ModelNames.idIfDifferent("gguf:qwen3.5-0.8b-q4_k_m", forReport = true))
        assertEquals("anthropic/claude-sonnet-5-5-20260301", ModelNames.idIfDifferent("anthropic/claude-sonnet-5-5-20260301"))
        assertNull(ModelNames.idIfDifferent("claude-opus-5-5"))
        assertNull(ModelNames.idIfDifferent(""))
    }

    @Test
    fun `GGUF header and file names are tidied`() {
        assertEquals("Qwen3.5 0.8B", ModelNames.gguf("Qwen3.5-0.8B-Q4_K_M.gguf"))
        assertEquals("Gemma 3n E2B it", ModelNames.gguf("gemma-3n-e2b-it"))
        assertEquals("Q4_K_M", ModelNames.quantInFileName("qwen2.5-1.5b-instruct-q4_k_m.gguf"))
        assertNull(ModelNames.quantInFileName("gemma-3-1b-it"))
    }

    @Test
    fun `fallback notes name a model the same way`() {
        val phone = ProviderConfig("d", "On this phone", ApiFormat.ON_DEVICE, "", "gguf:qwen3.5-0.8b-q4_k_m", requiresKey = false)
        assertEquals("Qwen3.5 0.8B (On this phone)", FallbackChain.label(phone, phone.model))
        val openAi = ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-x")
        assertEquals("gpt-x (OpenAI)", FallbackChain.label(openAi, "gpt-x"))
    }

    @Test
    fun `display joins version parts and title-cases words`() {
        assertEquals("Claude Opus 5.5", ModelNames.display("claude-opus-5-5"))
        assertEquals("Claude Sonnet 5.5", ModelNames.display("anthropic/claude-sonnet-5-5-20260301"))
        assertEquals("Claude 3.5 Sonnet", ModelNames.display("claude-3-5-sonnet-latest"))
        assertEquals("Gemini 3 Pro", ModelNames.display("gemini-3-pro"))
        assertEquals("Gemini 2.5 Flash Lite", ModelNames.display("gemini-2-5-flash-lite"))
        assertEquals("Gemini 2.5 Pro", ModelNames.display("gemini-2.5-pro"))
        assertEquals("Llama 3.1 70B", ModelNames.display("meta-llama/llama-3-1-70b:free"))
        assertEquals("Qwen3.5 Plus", ModelNames.display("qwen3.5-plus"))
        assertEquals("Kimi K2", ModelNames.display("kimi-k2"))
        assertEquals("Grok 4", ModelNames.display("grok-4"))
        assertEquals("Mistral Large", ModelNames.display("mistral_large"))
    }

    @Test
    fun `display keeps brand casing`() {
        assertEquals("GPT-5.2", ModelNames.display("gpt-5.2"))
        assertEquals("GPT-5.2", ModelNames.display("gpt-5-2"))
        assertEquals("GPT-5.2 Pro", ModelNames.display("openai/gpt-5-2-pro"))
        assertEquals("GPT-4o Mini", ModelNames.display("gpt-4o-mini"))
        assertEquals("GPT-3.5 Turbo", ModelNames.display("gpt-3.5-turbo"))
        assertEquals("GPT OSS 120B", ModelNames.display("gpt-oss-120b"))
        assertEquals("o3-mini", ModelNames.display("o3-mini"))
        assertEquals("o4-mini", ModelNames.display("o4-mini-2026-01-01"))
        assertEquals("o1", ModelNames.display("o1"))
        assertEquals("o3-pro", ModelNames.display("o3-pro"))
        assertEquals("DeepSeek V3.2", ModelNames.display("deepseek-v3-2"))
        assertEquals("DeepSeek R1", ModelNames.display("deepseek-r1"))
        assertEquals("GLM 4.6", ModelNames.display("glm-4-6"))
    }

    @Test
    fun `display writes sizes in capitals`() {
        assertEquals("Mixtral 8x7B Instruct", ModelNames.display("mixtral-8x7b-instruct"))
        assertEquals("Llama 3 70B", ModelNames.display("llama-3-70b"))
        assertEquals("Gemma 3n E2B IT", ModelNames.display("gemma-3n-e2b-it"))
        assertEquals("Qwen3 235B A22B", ModelNames.display("qwen3-235b-a22b"))
    }

    @Test
    fun `display never turns dates or long numbers into versions`() {
        assertEquals("GPT-4 0613", ModelNames.display("gpt-4-0613"))
        assertEquals("Gemini 2.0 Flash 001", ModelNames.display("gemini-2-0-flash-001"))
        assertEquals("Command R 08 2024", ModelNames.display("command-r-08-2024"))
        assertEquals("Model 123 4", ModelNames.display("model-123-4"))
    }

    @Test
    fun `display prefers a known name over the id`() {
        assertEquals("Claude Opus 5.5", ModelNames.display("claude-opus-5-5", known = "Claude Opus 5.5"))
        assertEquals("Opus, the big one", ModelNames.display("claude-opus-5-5", known = "  Opus, the big one "))
        // A blank name, or one that is only the id, is no name.
        assertEquals("Claude Opus 5.5", ModelNames.display("claude-opus-5-5", known = ""))
        assertEquals("Claude Opus 5.5", ModelNames.display("claude-opus-5-5", known = "   "))
        assertEquals("Claude Opus 5.5", ModelNames.display("claude-opus-5-5", known = "claude-opus-5-5"))
        assertEquals("Claude Opus 5.5", ModelNames.display("claude-opus-5-5", known = null))
    }

    @Test
    fun `display leaves GGUF names, written names and blanks alone`() {
        assertEquals("Qwen3.5 0.8B", ModelNames.display("gguf:qwen3.5-0.8b-q4_k_m"))
        assertEquals("Gemma 3 1B it", ModelNames.display("gguf:gemma-3-1b-it-q8_0"))
        assertEquals("Claude Opus 5.5", ModelNames.display("Claude Opus 5.5"))
        assertEquals("GPT-5.2", ModelNames.display("GPT-5.2"))
        assertEquals("", ModelNames.display(""))
        assertEquals("", ModelNames.display("  "))
        // Already humanised: running it again changes nothing.
        listOf("claude-opus-5-5", "gpt-5.2", "mixtral-8x7b-instruct", "o3-mini").forEach { id ->
            assertEquals(ModelNames.display(id), ModelNames.display(ModelNames.display(id)))
        }
    }

    @Test
    fun `the id row appears when the shown name differs from the id`() {
        // Against short(): as before.
        assertNull(ModelNames.idIfDifferent("claude-opus-5-5"))
        assertEquals("anthropic/claude-opus-5-5", ModelNames.idIfDifferent("anthropic/claude-opus-5-5"))
        // Against the name the screen shows.
        val id = "claude-opus-5-5"
        assertEquals(id, ModelNames.idIfDifferent(id, shown = ModelNames.display(id)))
        assertEquals(id, ModelNames.idIfDifferent(id, shown = "Claude Opus 5.5"))
        assertNull(ModelNames.idIfDifferent(id, shown = id))
        // A GGUF key stays off screens, and in a report.
        assertNull(ModelNames.idIfDifferent("gguf:qwen3.5-0.8b-q4_k_m", shown = "Qwen3.5 0.8B"))
        assertEquals("gguf:qwen3.5-0.8b-q4_k_m", ModelNames.idIfDifferent("gguf:qwen3.5-0.8b-q4_k_m", forReport = true, shown = "Qwen3.5 0.8B"))
    }

    @Test
    fun `a listed name drops the vendor an aggregator puts before it`() {
        assertEquals("Claude Opus 5.5", ModelNames.display("anthropic/claude-opus-5-5", "Anthropic: Claude Opus 5.5"))
        assertEquals("Qwen3 235B A22B", ModelNames.display("qwen/qwen3-235b-a22b", " Qwen: Qwen3 235B A22B "))
        // Only a short vendor before ": " counts, and a name that is only a vendor stays whole.
        assertEquals("Anthropic:", ModelNames.display("x", "Anthropic:"))
        assertEquals("Claude Opus 5.5", ModelNames.display("claude-opus-5-5", "Claude Opus 5.5"))
    }

    @Test
    fun `a date's zero-padded parts are never joined as a version`() {
        assertEquals("Gemini 2.5 Flash Preview 05 20", ModelNames.display("gemini-2.5-flash-preview-05-20"))
        assertEquals("Gemini 2.5 Pro Exp 03 25", ModelNames.display("gemini-2.5-pro-exp-03-25"))
        assertEquals("Claude Opus 5.5", ModelNames.display("claude-opus-5-5"))
        assertEquals("DeepSeek V3.2", ModelNames.display("deepseek-v3-2"))
    }

    @Test
    fun `more brands and expert counts are written as their makers write them`() {
        assertEquals("ChatGPT-4o", ModelNames.display("chatgpt-4o-latest"))
        assertEquals("GPT-4o Mini TTS", ModelNames.display("gpt-4o-mini-tts"))
        assertEquals("QwQ 32B", ModelNames.display("qwq-32b"))
        assertEquals("MiniMax M2", ModelNames.display("minimax-m2"))
        assertEquals("Llama 4 Maverick 17B 128E Instruct", ModelNames.display("llama-4-maverick-17b-128e-instruct"))
    }

    @Test
    fun `an Ollama size tag is kept in the display name only`() {
        assertEquals("Qwen3 8B", ModelNames.display("qwen3:8b"))
        assertEquals("Llama3.1 70B", ModelNames.display("llama3.1:70b"))
        assertEquals("Llama3.1 70B", ModelNames.display("llama3.1:70b-instruct-q4_k_m"))
        assertEquals("Llama3.2", ModelNames.display("llama3.2:latest"))
        // short() still drops the tag: logs and exports keep their ids.
        assertEquals("qwen3", ModelNames.short("qwen3:8b"))
    }

    @Test
    fun `a Bedrock id loses its vendor and version`() {
        assertEquals("Claude 3.5 Sonnet", ModelNames.display("anthropic.claude-3-5-sonnet-20240620-v1:0"))
        assertEquals("Claude 3.5 Sonnet", ModelNames.display("us.anthropic.claude-3-5-sonnet-20240620-v1:0"))
        assertEquals("Llama3 70B Instruct", ModelNames.display("meta.llama3-70b-instruct-v1:0"))
        // Without a vendor prefix a trailing version is part of the name.
        assertEquals("DeepSeek V3", ModelNames.display("deepseek-v3"))
    }

    @Test
    fun `every cross-region prefix Bedrock takes comes off a model id`() {
        for (geo in listOf("global", "us", "eu", "jp", "au", "apac")) {
            assertEquals("Claude Opus 5.5", ModelNames.display("$geo.anthropic.claude-opus-5-5"), geo)
        }
    }

    @Test
    fun `a listed name that is the id or the short id is humanised instead`() {
        assertEquals("GPT OSS 120B", ModelNames.display("openai/gpt-oss-120b", "gpt-oss-120b"))
        assertEquals("GPT OSS 120B", ModelNames.display("openai/gpt-oss-120b", "GPT-OSS-120B".lowercase()))
        assertEquals("GPT OSS 120B", ModelNames.display("openai/gpt-oss-120b", "openai/gpt-oss-120b"))
        assertEquals("Claude Opus 5.5", ModelNames.display("claude-opus-5-5", "Claude Opus 5.5"))
    }

    @Test
    fun `only a short vendor without digits is dropped from a listed name`() {
        assertEquals("Llama 3: Instruct", ModelNames.display("x", "Llama 3: Instruct"))
        assertEquals("Instruct", ModelNames.display("x", "Llama: Instruct"))
        assertEquals("Claude Opus 5.5", ModelNames.display("x", "Anthropic: Claude Opus 5.5"))
        assertEquals("A very long vendor name that goes on and on: Model", ModelNames.display("x", "A very long vendor name that goes on and on: Model"))
    }

    @Test
    fun `a GGUF key with no name is never shown`() {
        assertEquals("", ModelNames.short("gguf:"))
        assertEquals("", ModelNames.display("gguf:"))
        assertEquals("", ModelNames.display(" gguf: "))
        assertEquals("Model", ModelNames.display("gguf:model"))
    }
}
