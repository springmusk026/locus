package dev.locus

import dev.locus.core.data.updates.StoreRestart
import dev.locus.core.data.updates.StoreUpdateState
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** When the app-wide "Update ready" notice shows in the Play build (docs/design/updates.md, "Play build"). */
class StoreUpdateNoticeTest {
    private fun notice(state: StoreUpdateState, busy: Boolean = false, restart: StoreRestart = StoreRestart.None, dismissed: Boolean = false) =
        StoreUpdateNoticeViewModel.noticeFor(state, busy, restart, dismissed)

    @Test
    fun `only a downloaded update is announced, with the restart the moment allows`() {
        assertNull(notice(StoreUpdateState.Available(versionCode = 110)))
        assertNull(notice(StoreUpdateState.Downloading(1, 2)))
        assertEquals(StoreUpdateNotice.Ready(busy = false), notice(StoreUpdateState.Downloaded))
        assertEquals(StoreUpdateNotice.Ready(busy = true), notice(StoreUpdateState.Downloaded, busy = true))
    }

    @Test
    fun `Not now and a restart already waiting for a task keep it away, and an imminent restart says so`() {
        assertNull(notice(StoreUpdateState.Downloaded, dismissed = true))
        assertNull(notice(StoreUpdateState.Downloaded, busy = true, restart = StoreRestart.WaitingForTask))
        assertEquals(StoreUpdateNotice.Restarting, notice(StoreUpdateState.Downloaded, restart = StoreRestart.Restarting, dismissed = true))
    }
}
