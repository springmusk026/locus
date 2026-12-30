package dev.locus.feature.chat

/**
 * A file a reply hands over or names, as the chat's file list shows it ([ChatFilesGroup]): the files
 * Locus's own agent sends (send_file) and the ones an external agent sends or names, in one shape so
 * both chats draw them the same way (docs/design/unified-agent-chats.md, "Files in a reply").
 */
internal data class ChatFile(
    val key: String,
    val name: String,
    /** The full path as the agent named it: Copy path, and TalkBack's label for a file not on the phone. Never drawn in the list. */
    val path: String,
    val status: Status,
    /** The file on the phone, when [status] is [Status.READY]. */
    val info: SentFileInfo? = null,
    /** What the agent said the file is (send_file's note); shown instead of the folder. */
    val note: String? = null,
    /** The agent changed this file in the turn (its changes card lists it), rather than only naming it. */
    val changed: Boolean = false,
) {
    enum class Status {
        /** On the phone: Open, Share, Save. */
        READY,

        /** Locus's own agent sent it, but it's no longer in the workspace. */
        GONE,

        /** An external agent named it, but it isn't there. */
        MISSING,

        /** On the SSH machine the agent runs on: named, not fetched. */
        REMOTE,

        /** Still being looked up. */
        LOOKING,
    }

    val ready: Boolean get() = status == Status.READY && info != null
    val image: Boolean get() = ready && info?.mimeType?.startsWith("image/") == true
}

/** How many rows a long list shows before "Show all". */
internal const val FILES_SHOWN = 3

/**
 * The files to draw (a reply's files, or a turn's changes): all of them when [expanded] or when hiding would save at most one row (a
 * "Show all 4 files" row in place of the fourth file saves nothing), otherwise the first [FILES_SHOWN].
 */
internal fun <T> shownFiles(files: List<T>, expanded: Boolean): List<T> =
    if (expanded || !collapsible(files.size)) files else files.take(FILES_SHOWN)

/** Whether a list of [count] files folds behind "Show all". */
internal fun collapsible(count: Int): Boolean = count > FILES_SHOWN + 1

/**
 * [files] once each, in the order they came: the same key twice, or the same file on the phone reached
 * two ways (sent and also named in the text), keeps the first.
 */
internal fun distinctFiles(files: List<ChatFile>): List<ChatFile> {
    val keys = HashSet<String>()
    val stored = HashSet<String>()
    return files.filter { f ->
        val where = f.info?.relativePath?.takeIf { f.ready }
        val fresh = f.key !in keys && (where == null || where !in stored)
        if (fresh) {
            keys += f.key
            where?.let(stored::add)
        }
        fresh
    }
}

/**
 * The folder a file is in, short enough for a list row: the last two folders ("…/data/backup"), the
 * workspace's own `/workspace/` left off. Null for a file at the top. The full path stays a tap away
 * (Copy path) and in TalkBack's label.
 */
internal fun shortFolder(path: String): String? = folderOf(path, FOLDERS_SHOWN)

/** The folder a file is in, whole ("garden-app/src/checkout"), for a line with room for it. */
internal fun wholeFolder(path: String): String? = folderOf(path, Int.MAX_VALUE)

private fun folderOf(path: String, most: Int): String? {
    val inWorkspace = path.startsWith(WORKSPACE)
    val rel = if (inWorkspace) path.removePrefix(WORKSPACE) else path
    val folders = rel.split('/').filter { it.isNotEmpty() }.dropLast(1)
    val absolute = !inWorkspace && path.startsWith("/")
    return when {
        folders.isEmpty() -> null
        folders.size <= most -> (if (absolute) "/" else "") + folders.joinToString("/")
        else -> "…/" + folders.takeLast(most).joinToString("/")
    }
}

private const val WORKSPACE = "/workspace/"
private const val FOLDERS_SHOWN = 2
