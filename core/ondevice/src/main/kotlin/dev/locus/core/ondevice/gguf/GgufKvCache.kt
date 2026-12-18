package dev.locus.core.ondevice.gguf

import java.io.File
import java.security.MessageDigest

/**
 * Saved llama.cpp KV caches, one per chat, so a reopened chat reads only its new message instead of the whole
 * transcript (docs/design/llamacpp.md, "KV cache across reopen"). Each chat has a state file written by
 * `llama_state_seq_save_file` and a sidecar ([KvMeta]); a state is handed out only when the sidecar's key matches
 * exactly, and anything that doesn't match is deleted on sight. Together the files stay under [capBytes], the
 * least recently used going first.
 *
 * Pure file logic, so it's tested on the JVM; [freeBytes] and [now] are injectable for that. Every method that
 * touches the files is synchronized: saves run in the background while chats are deleted on other threads.
 */
internal class GgufKvCache(
    private val dir: File,
    val capBytes: Long = CAP_BYTES,
    private val marginBytes: Long = MARGIN_BYTES,
    private val freeBytes: () -> Long = { dir.usableSpace },
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Bumped by [invalidate], so a save that started before a chat was deleted can't write it back ([commit]). */
    private val epochs = HashMap<String, Int>()

    @Synchronized
    fun epoch(chatId: String): Int = epochs[chatId] ?: 0

    /** Where the bridge writes a new state before [commit] puts it in place: a crash mid-write leaves only this. */
    fun scratchFile(chatId: String): File = file(chatId, SCRATCH).also { dir.mkdirs() }

    /**
     * [key]'s chat's saved state when it was made under [key] and covers the start of [prefix]; otherwise its files
     * are deleted (another model, context or version, a damaged sidecar, a transcript that went another way) and
     * the turn reads the transcript in full, as without a cache.
     */
    @Synchronized
    fun find(key: KvKey, prefix: List<String>): File? {
        val state = file(key.chatId, STATE)
        val meta = runCatching { KvMeta.decode(file(key.chatId, META).readText()) }.getOrNull()
        val usable = meta != null && meta.key == key && state.length() == meta.bytes && KvPrefix.usable(meta.prefix, prefix)
        if (usable) return state
        delete(key.chatId)
        return null
    }

    /** Marks [chatId]'s state as just used: the least recently used go first. */
    @Synchronized
    fun touch(chatId: String) {
        file(chatId, STATE).setLastModified(now())
    }

    /** Whether there's room to save: below [capBytes] plus [marginBytes] free, a save could fill the disk. */
    val hasRoom: Boolean get() = freeBytes() >= capBytes + marginBytes

    /**
     * Puts the [bytes]-byte state in [scratch] in place as [key]'s chat's, with its sidecar, then evicts down to the
     * cap. False, with nothing kept, when the save failed, the file isn't the size the bridge reported, or the chat
     * was invalidated since [epoch] was read. A state over [capBytes] on its own could never be kept: only the
     * scratch file goes, and the chat's previous state and every other chat's stay.
     */
    @Synchronized
    fun commit(key: KvKey, prefix: List<String>, tokens: Int, scratch: File, bytes: Long, epoch: Int): Boolean {
        val chatId = key.chatId
        val fits = bytes <= capBytes
        // The old sidecar goes first: a crash between the steps leaves a state without one, which is never loaded.
        if (fits) file(chatId, META).delete()
        val state = file(chatId, STATE)
        val whole = fits && bytes > 0 && scratch.length() == bytes
        if (epoch != epoch(chatId) || !whole || !scratch.renameTo(state)) {
            scratch.delete()
            if (fits) delete(chatId)
            return false
        }
        state.setLastModified(now())
        val written = runCatching {
            val temp = file(chatId, META + SCRATCH)
            temp.writeText(KvMeta(key, prefix, tokens, bytes).encode())
            check(temp.renameTo(file(chatId, META)))
        }.isSuccess
        if (!written) delete(chatId)
        evict()
        return written && state.exists()
    }

    /** Deletes [chatId]'s saved state: the chat was deleted, rewound or edited. A save already under way is dropped. */
    @Synchronized
    fun invalidate(chatId: String) {
        epochs[chatId] = epoch(chatId) + 1
        delete(chatId)
    }

    /**
     * At start: deletes states of another format [VERSION], sidecars that don't read, either half of a pair alone
     * and scratch files a crash left behind. Nothing else: a state for a deleted model simply ages out.
     */
    @Synchronized
    fun sweep() {
        val files = dir.listFiles().orEmpty()
        val kept = files.filter { it.name.endsWith(META) }.mapNotNull { meta ->
            val stem = meta.name.removeSuffix(META)
            val ok = runCatching { KvMeta.decode(meta.readText()) }.getOrNull()?.key?.version == VERSION
            stem.takeIf { ok && File(dir, stem + STATE).isFile }
        }.toSet()
        files.filter { it.name.substringBefore('.') !in kept || it.name.endsWith(SCRATCH) }.forEach { it.delete() }
    }

    /**
     * Deletes the least recently used states until the rest fit [capBytes]. A state alone over the cap goes first,
     * by itself: no other state is deleted to make room for one that could never fit.
     */
    private fun evict() {
        val states = dir.listFiles().orEmpty().filter { it.name.endsWith(STATE) }.sortedBy { it.lastModified() }
        var total = states.filter { it.length() <= capBytes }.sumOf { it.length() }
        for (state in states) {
            val tooBig = state.length() > capBytes
            if (!tooBig && total <= capBytes) continue
            if (!tooBig) total -= state.length()
            state.delete()
            File(dir, state.name.removeSuffix(STATE) + META).delete()
        }
    }

    private fun delete(chatId: String) {
        for (suffix in listOf(STATE, META, SCRATCH, META + SCRATCH)) file(chatId, suffix).delete()
    }

    private fun file(chatId: String, suffix: String): File = File(dir, stem(chatId) + suffix)

    companion object {
        /** The state format: the layout of these files, with the llama.cpp release whose state it is (tools/build-llama.sh). */
        const val VERSION = "1-b12066"

        /** All states together; a 3B model's 4K-token state is about 450 MB. */
        const val CAP_BYTES = 512L * 1024 * 1024

        /** Free space kept beyond the cap before a save, so a state never fills the phone's storage. */
        const val MARGIN_BYTES = 256L * 1024 * 1024

        private const val STATE = ".kv"
        private const val META = ".meta"
        private const val SCRATCH = ".tmp"
        private const val STEM_CHARS = 32

        /** File names from a hash: chat ids are app-made, but a name is never built from them directly. */
        private fun stem(chatId: String): String =
            MessageDigest.getInstance("SHA-256").digest(chatId.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(STEM_CHARS)
    }
}
