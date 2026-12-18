package dev.locus.core.agent.tools

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock

/**
 * Which files each chat has read, and the version it read, so the edit tools can refuse to change a
 * file the chat hasn't looked at (Claude Code's read-before-edit rule). Kept in memory only, keyed by
 * the chat (or helper) id from [dev.locus.core.agent.ToolCallContext]: after Locus restarts a chat
 * reads a file again before changing it, which costs one call and never loses work.
 *
 * Reading any part of a file with read_file counts, as do the chat's own writes and edits.
 */
class FileReads(private val maxChats: Int = 64, private val maxFilesPerChat: Int = 4_096) {
    /**
     * What the chat last saw of a file: its size and time, and a hash to tell a touch from a change.
     * [racy]: the file was modified within [RACY_MS] of being seen, so a change in the same clock tick
     * (file times are coarse) could leave size and time alike; such a stamp is always checked by hash.
     */
    private data class Stamp(val modified: Long, val length: Long, val sha256: String, val racy: Boolean = isRacy(modified))

    // Access-ordered, so the least recently used chat is dropped first.
    private val chats = object : LinkedHashMap<String, LinkedHashMap<String, Stamp>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LinkedHashMap<String, Stamp>>) = size > maxChats
    }

    /** Files the user undid while a chat had them read, per chat: they read as [State.REVERTED] until read again. */
    private val reverted = HashMap<String, MutableSet<String>>()

    /** A per-file lock and how many runs hold or wait for it, so it can be dropped when none do. */
    private class KeyLock {
        val lock = ReentrantLock()
        var users = 0
    }

    /** The locks in use, by key; guarded by itself, never by this object's monitor. */
    private val locks = HashMap<String, KeyLock>()

    /**
     * Runs [block] while holding the lock for the file known by [key] (its canonical path, or a connected
     * folder's [ConnectedFiles.Target.readKey]). The write tools hold it from the read check through the
     * write and the new stamp, so of two runs (a chat and its helpers run tools at the same time) that read
     * the same version, the second to write sees it changed and is told to read it again. Other files'
     * writes don't wait, and this object's monitor isn't held during the file IO.
     */
    fun <T> locked(key: String, block: () -> T): T {
        val held = synchronized(locks) { locks.getOrPut(key) { KeyLock() }.also { it.users++ } }
        held.lock.lock()
        try {
            return block()
        } finally {
            held.lock.unlock()
            synchronized(locks) { if (--held.users == 0) locks.remove(key) }
        }
    }

    /** The state of [file] for [chat]'s purposes. [REVERTED]: the user undid changes to it since the chat read it. */
    enum class State { NEW_FILE, READ, NOT_READ, CHANGED, REVERTED }

    /** Records that [chat] has seen [file] as it is now on disk. */
    @Synchronized
    fun record(chat: String, file: File) {
        if (!file.isFile) return
        put(chat, file.canonicalPath, stamp(file))
    }

    /**
     * Records that [chat] has seen the file known by [key] (a connected folder's file,
     * [ConnectedFiles.Target.readKey]) with these [modified], [length] and [sha256].
     */
    @Synchronized
    fun record(chat: String, key: String, modified: Long, length: Long, sha256: String) = put(chat, key, Stamp(modified, length, sha256))

    private fun put(chat: String, key: String, stamp: Stamp) {
        val files = chats.getOrPut(chat) {
            object : LinkedHashMap<String, Stamp>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Stamp>) = size > maxFilesPerChat
            }
        }
        files[key] = stamp
        reverted[chat]?.remove(key)
    }

    /**
     * The user undid changes to [file] (from the changes card): every chat that had read it must read it
     * again before changing it, so none edits from a view that's now out of date.
     */
    @Synchronized
    fun invalidate(file: File) = invalidate(file.canonicalPath)

    /** [invalidate] for a file known by [key] (a connected folder's file). */
    @Synchronized
    fun invalidate(key: String) {
        chats.forEach { (chat, files) ->
            if (files.remove(key) != null) reverted.getOrPut(chat) { HashSet() } += key
        }
    }

    @Synchronized
    fun state(chat: String, file: File): State {
        if (!file.exists()) return State.NEW_FILE
        return state(chat, file.canonicalPath, file.lastModified(), file.length()) { stamp(file).sha256 }
    }

    /**
     * [state] for a file known by [key] that exists now with [modified] and [length]; [sha256] is asked
     * for only when those differ from what the chat saw.
     */
    @Synchronized
    fun state(chat: String, key: String, modified: Long, length: Long, sha256: () -> String): State {
        val seen = chats[chat]?.get(key)
            ?: return if (reverted[chat]?.contains(key) == true) State.REVERTED else State.NOT_READ
        if (modified == seen.modified && length == seen.length && !seen.racy) return State.READ
        // Touched but not changed (a formatter that left it alone, a `touch`) still counts as read.
        val now = sha256()
        if (now != seen.sha256) return State.CHANGED
        chats[chat]?.put(key, Stamp(modified, length, now))
        return State.READ
    }

    /** Forgets everything [chat] read, e.g. when the chat is deleted. */
    @Synchronized
    fun forget(chat: String) {
        chats.remove(chat)
        reverted.remove(chat)
    }

    private fun stamp(file: File): Stamp {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return Stamp(file.lastModified(), file.length(), digest.digest().joinToString("") { "%02x".format(it) })
    }

    private companion object {
        /** Coarser than any file time Locus meets (FAT and some document providers keep 2 s). */
        const val RACY_MS = 2_000L

        fun isRacy(modified: Long) = System.currentTimeMillis() - modified < RACY_MS
    }
}
