package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpSessionPage
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.lock.AppLock

/**
 * [page] of [agentId]'s sessions (on [hostId], null: the phone) as the sheet may show it: a session of a locked chat this
 * unlock doesn't cover keeps its place, without its title (docs/design/app-lock.md, "Inside Locus"). [lock] null: no lock (tests).
 */
internal suspend fun ExternalAgents.withoutLockedTitles(page: AcpSessionPage, agentId: String, hostId: String?, lock: AppLock?): AcpSessionPage {
    val status = lock?.loaded()?.takeIf { it.settings.lockedChats.isNotEmpty() } ?: return page
    return page.copy(sessions = page.sessions.map { s -> if (status.redactInApp(chatOfSession(agentId, hostId, s.sessionId))) s.copy(title = null, locked = true) else s })
}
