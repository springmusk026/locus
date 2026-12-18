package dev.locus.core.ondevice.gguf

import dev.locus.core.llm.ChatRequest
import dev.locus.core.ondevice.OnDeviceText
import kotlinx.serialization.json.JsonArray
import java.io.StringReader
import java.io.StringWriter
import java.security.MessageDigest
import java.util.Properties

/**
 * What a saved KV state was made under. llama.cpp's state holds raw keys and values, laid out by the model's
 * weights and the context's size and batch, so a state is loaded only into a session where all of this is the
 * same. The model is identified by its file (path, size, modification time): a re-imported file is another model.
 * [version] is [GgufKvCache.VERSION]: bumped when the state format or llama.cpp changes.
 */
internal data class KvKey(
    val chatId: String,
    val modelPath: String,
    val modelBytes: Long,
    val modelModified: Long,
    val contextTokens: Int,
    val batch: Int,
    val version: String = GgufKvCache.VERSION,
)

/**
 * The sidecar of a saved state: its [key], the fingerprints of the messages it covers ([KvPrefix]), how many
 * tokens it holds and the state file's size, which catches a file cut short.
 */
internal data class KvMeta(val key: KvKey, val prefix: List<String>, val tokens: Int, val bytes: Long) {

    fun encode(): String {
        val p = Properties()
        p["version"] = key.version
        p["chat"] = key.chatId
        p["model.path"] = key.modelPath
        p["model.bytes"] = key.modelBytes.toString()
        p["model.modified"] = key.modelModified.toString()
        p["ctx"] = key.contextTokens.toString()
        p["batch"] = key.batch.toString()
        p["prefix"] = prefix.joinToString(",")
        p["tokens"] = tokens.toString()
        p["bytes"] = bytes.toString()
        return StringWriter().also { p.store(it, null) }.toString()
    }

    companion object {
        /** The sidecar in [text], or null when anything is missing or malformed. */
        fun decode(text: String): KvMeta? = runCatching {
            val p = Properties().apply { load(StringReader(text)) }
            fun s(name: String): String = requireNotNull(p.getProperty(name))
            val key = KvKey(
                chatId = s("chat"),
                modelPath = s("model.path"),
                modelBytes = s("model.bytes").toLong(),
                modelModified = s("model.modified").toLong(),
                contextTokens = s("ctx").toInt(),
                batch = s("batch").toInt(),
                version = s("version"),
            )
            KvMeta(key, s("prefix").split(',').filter { it.isNotEmpty() }, s("tokens").toInt(), s("bytes").toLong())
        }.getOrNull()
    }
}

/**
 * Fingerprints of what a request renders from: the declared tools first, then each message as it crosses JNI
 * ([GgufWire.messages], the system prompt included). Kotlin never sees the tokens, so this is how a saved state
 * is judged worth loading before llama.cpp reads it. It decides only whether to load: the bridge compares the
 * loaded tokens with the new prompt and keeps only the matching prefix, so a wrong guess costs time, never output.
 */
internal object KvPrefix {
    /** The state is loaded only when the tools and the first message (the chat's frozen system prompt) match. */
    const val MIN_SHARED = 2

    private const val HASH_CHARS = 16

    fun of(request: ChatRequest, withTools: Boolean): List<String> {
        val tools = if (withTools) JsonArray(OnDeviceText.tools(request).map(GgufWire::tool)).toString() else ""
        return of(tools, GgufWire.messages(request.system, request.messages).map { it.toString() })
    }

    fun of(tools: String, messages: List<String>): List<String> = listOf(hash(tools)) + messages.map(::hash)

    /** How many leading fingerprints [saved] and [current] share. */
    fun shared(saved: List<String>, current: List<String>): Int =
        saved.zip(current).takeWhile { (a, b) -> a == b }.size

    fun usable(saved: List<String>, current: List<String>): Boolean = shared(saved, current) >= MIN_SHARED

    /** SHA-256, shortened: 64 bits tell messages of one chat apart, and the bridge checks every token anyway. */
    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(HASH_CHARS)
}
