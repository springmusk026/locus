package dev.locus.core.ondevice

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.ondevice.gguf.GgufKvCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The llama.cpp KV caches saved per chat (docs/design/llamacpp.md, "KV cache across reopen"), in the app's
 * no-backup folder: they hold the chat's text in another form, are large, and are rebuilt from the transcript
 * whenever they're missing. The chats' code calls [invalidate] when a chat is deleted, rewound or edited.
 */
@Singleton
class OnDeviceKvCache @Inject constructor(@param:ApplicationContext private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal val store: GgufKvCache by lazy { GgufKvCache(File(context.noBackupFilesDir, DIR)) }

    init {
        // States of another format can never be loaded: removed once at start, off the main thread.
        scope.launch { runCatching { store.sweep() } }
    }

    /** [store], or null when the folder can't be used: on-device chats then work as without a cache. */
    internal fun storeOrNull(): GgufKvCache? = runCatching { store }.getOrNull()

    /**
     * Deletes [chatId]'s saved state; a save of it already under way is dropped. Done before returning, so the
     * chat's next turn can't load what was there before the edit or rewind.
     */
    suspend fun invalidate(chatId: String) = forget(listOf(chatId))

    /** [invalidate] for each of [chatIds]: a deleted chat with its helper chats. */
    suspend fun forget(chatIds: Collection<String>) {
        if (chatIds.isEmpty()) return
        withContext(Dispatchers.IO) { runCatching { chatIds.forEach(store::invalidate) } }
    }

    private companion object {
        const val DIR = "gguf-kv"
    }
}
