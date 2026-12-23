package dev.locus.core.model

/**
 * Which backups a chat's run may use (docs/design/fallbacks.md, "Per project and chat"): the stricter of its
 * project's [AppSettings.projectBackupUse] and its own [AppSettings.chatBackupUse]. A chat can narrow what its
 * project allows, never widen it. Every run reads it as its turn starts, from the settings that turn read.
 */
object BackupRules {
    /** The stricter of [a] and [b]. */
    fun stricter(a: BackupUse, b: BackupUse): BackupUse = if (b.ordinal > a.ordinal) b else a

    /** What project [projectId] allows; [BackupUse.LIST] outside projects. */
    fun ofProject(settings: AppSettings, projectId: String?): BackupUse = projectId?.let { settings.projectBackupUse[it] } ?: BackupUse.LIST

    /** What chat [conversationId] asked for itself; [BackupUse.LIST] means it follows its project. */
    fun ofChat(settings: AppSettings, conversationId: String?): BackupUse = conversationId?.let { settings.chatBackupUse[it] } ?: BackupUse.LIST

    /** What applies to a run of chat [conversationId] in project [projectId]. */
    fun effective(settings: AppSettings, projectId: String?, conversationId: String?): BackupUse =
        stricter(ofProject(settings, projectId), ofChat(settings, conversationId))

    /**
     * Whose setting [effective] comes from: the chat's only when it's stricter than its project's (changing the chat
     * wouldn't help otherwise). Null when nothing narrows the list.
     */
    fun limit(settings: AppSettings, projectId: String?, conversationId: String?): BackupLimit? {
        val project = ofProject(settings, projectId)
        val chat = ofChat(settings, conversationId)
        val use = stricter(project, chat)
        return if (use == BackupUse.LIST) null else BackupLimit(use, byChat = chat.ordinal > project.ordinal)
    }

    /** Whether [use] lets a chat on [primary] move to [backup]. Another key of the same provider isn't a backup model: key pools always work. */
    fun allows(use: BackupUse, primary: ProviderConfig, backup: ProviderConfig): Boolean = when (use) {
        BackupUse.LIST -> true
        BackupUse.SAME_PROVIDER -> backup.id == primary.id
        BackupUse.NONE -> false
    }

    /**
     * The [limit] a failed run of [primaryModel] on [primary] names, only when it left out at least one backup the
     * user's list would have given ([FallbackChain.resolve]). Null with nothing left out: no backups set up, an
     * on-device chat, or a list with nothing but the same provider's models under [BackupUse.SAME_PROVIDER].
     */
    fun leftOut(settings: AppSettings, primary: ProviderConfig, primaryModel: String, projectId: String?, conversationId: String?): BackupLimit? {
        val limit = limit(settings, projectId, conversationId) ?: return null
        val kept = FallbackChain.resolve(settings, primary, primaryModel, limit.use).size
        return limit.takeIf { kept < FallbackChain.resolve(settings, primary, primaryModel).size }
    }

    /** [map] with [id] set to [use]: the default ([BackupUse.LIST]) isn't stored. */
    fun with(map: Map<String, BackupUse>, id: String, use: BackupUse): Map<String, BackupUse> = if (use == BackupUse.LIST) map - id else map + (id to use)

    /**
     * [chats] with each of [chatIds] holding at least [use] (a project's choice, as the project is deleted): a chat whose
     * own choice is looser gets [use], a stricter one keeps its own. So a chat moved out of a deleted project is never
     * looser than it was in it.
     */
    fun inherit(chats: Map<String, BackupUse>, chatIds: Collection<String>, use: BackupUse): Map<String, BackupUse> =
        chatIds.fold(chats) { map, id -> with(map, id, stricter(map[id] ?: BackupUse.LIST, use)) }
}
