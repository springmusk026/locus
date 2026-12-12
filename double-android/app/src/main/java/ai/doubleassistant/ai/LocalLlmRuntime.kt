package ai.doubleassistant.ai

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Strictly on-device inference. This class has no HTTP client, API-key field, or cloud fallback.
 * Engine initialization and token generation must stay off the main thread.
 */
class LocalLlmRuntime(private val modelFile: File) : AutoCloseable {
    private var engine: Engine? = null
    private var conversation: Conversation? = null

    suspend fun initialize(systemPrompt: String) = withContext(Dispatchers.IO) {
        check(modelFile.isFile && modelFile.length() > 1_000_000_000L) {
            "ยังไม่พบไฟล์โมเดลที่สมบูรณ์ กรุณาดาวน์โหลดใหม่"
        }
        val localEngine = Engine(EngineConfig(modelPath = modelFile.absolutePath, backend = Backend.CPU()))
        try {
            localEngine.initialize()
            val localConversation = localEngine.createConversation(
                ConversationConfig(systemInstruction = Contents.of(systemPrompt))
            )
            engine = localEngine
            conversation = localConversation
        } catch (error: Throwable) {
            localEngine.close()
            throw error
        }
    }

    fun reply(prompt: String): Flow<String> {
        val active = checkNotNull(conversation) { "Local model has not been initialized" }
        return active.sendMessageStream(prompt).map { it.text }.filter { it.isNotEmpty() }
    }

    override fun close() {
        conversation?.close()
        conversation = null
        engine?.close()
        engine = null
    }
}
