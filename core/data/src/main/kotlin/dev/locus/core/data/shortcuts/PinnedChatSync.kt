package dev.locus.core.data.shortcuts

/** A shortcut the user put on the home screen, as the launcher has it now. */
data class PinnedShortcut(val id: String, val label: String, val enabled: Boolean)

/**
 * What to do to the chats on the home screen so they say what they should (docs/design/android-bridge.md). A pinned
 * shortcut that shares an id with a dynamic one takes that one's label when the dynamic ones are published, but keeps
 * its label once the id leaves them, so it would go on naming a chat that was locked since, or Lock Locus turned on.
 * Pure, so it is tested on the JVM; ChatShortcuts applies it.
 */
object PinnedChatSync {
    /**
     * [relabel]: shortcut id to the label it should have (applied after [enable], before [disable]); [disable]: a
     * deleted chat's shortcuts, greyed on the home screen with a short message; [enable]: shortcuts whose chat is back.
     */
    data class Changes(val relabel: Map<String, String> = emptyMap(), val disable: List<String> = emptyList(), val enable: List<String> = emptyList()) {
        val isEmpty: Boolean get() = relabel.isEmpty() && disable.isEmpty() && enable.isEmpty()
    }

    /**
     * [labels]: what each chat that can be pinned should say now, by chat id ([ChatShortcutPlan.labels]); [gone]: the
     * chats of [pinned] that no longer exist. A chat in neither (it exists but isn't listed) gets [generic]. A deleted
     * chat's shortcut loses its title before it's disabled, so nothing on the home screen names it.
     */
    fun decide(pinned: List<PinnedShortcut>, labels: Map<String, String>, gone: Set<String>, generic: String): Changes {
        val relabel = mutableMapOf<String, String>()
        val disable = mutableListOf<String>()
        val enable = mutableListOf<String>()
        pinned.forEach { shortcut ->
            val chat = ChatShortcutPlan.chatOf(shortcut.id)
            val wanted = if (chat == null || chat in gone) generic else labels[chat] ?: generic
            when {
                chat == null -> Unit
                // Deleted: once, while it still works.
                chat in gone -> if (shortcut.enabled) {
                    if (shortcut.label != generic) relabel[shortcut.id] = generic
                    disable += shortcut.id
                }
                // Back (a restore): working again, its intent and label made anew.
                !shortcut.enabled -> {
                    enable += shortcut.id
                    relabel[shortcut.id] = wanted
                }
                shortcut.label != wanted -> relabel[shortcut.id] = wanted
            }
        }
        return Changes(relabel, disable, enable)
    }
}
