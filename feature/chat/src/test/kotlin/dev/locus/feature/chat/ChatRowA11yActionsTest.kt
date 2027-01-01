package dev.locus.feature.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.locus.core.data.shortcuts.PinRequest
import dev.locus.core.model.Conversation
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** TalkBack's Actions menu on a chat row mirrors its menu ([ChatRowMenuItems]). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ChatRowA11yActionsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val host = A11yHost(compose)

    @Before fun setUp() = host.register()

    @After fun tearDown() = host.close()

    private fun row(pinned: Boolean = false, locked: Boolean = false, redacted: Boolean = false, muted: Boolean = false) = ConversationRow(
        Conversation("c1", if (redacted) "" else "Trip to Lisbon", "a", "", 0, 1, pinned = pinned),
        running = false, needsApproval = false, locked = locked, redacted = redacted, muted = muted,
    )

    private fun actions(
        pins: MutableList<String> = mutableListOf(),
        deletes: MutableList<String> = mutableListOf(),
        lockAvailable: Boolean = false,
        select: Boolean = false,
        shortcut: HomeShortcut? = null,
    ) = RowActions(
        open = {}, openAt = { _, _ -> },
        pin = { pins += it.conversation.id }, rename = {}, delete = { deletes += it.conversation.id },
        lockAvailable = lockAvailable, select = if (select) ({ _: ConversationRow -> }) else null, homeShortcut = shortcut,
    )

    @Test
    fun `an unpinned chat offers Pin, Rename and Delete`() {
        host.show { ConversationRowItem(row(), actions()) }
        assertEquals(listOf("Pin to top", "Rename", "Delete"), host.labels())
    }

    @Test
    fun `a pinned chat offers Unpin`() {
        host.show { ConversationRowItem(row(pinned = true), actions()) }
        assertEquals(listOf("Unpin", "Rename", "Delete"), host.labels())
    }

    @Test
    fun `a hidden locked chat has no Rename and offers Unlock even without a screen lock`() {
        host.show { ConversationRowItem(row(locked = true, redacted = true), actions(lockAvailable = false)) }
        assertEquals(listOf("Pin to top", "Unlock this chat", "Delete"), host.labels())
    }

    @Test
    fun `Lock chat and Select appear only where the menu has them, in the menu's order`() {
        host.show { ConversationRowItem(row(), actions(lockAvailable = true, select = true)) }
        assertEquals(listOf("Pin to top", "Rename", "Lock this chat", "Select", "Delete"), host.labels())
    }

    @Test
    fun `Mute stands between Rename and Lock, and says Unmute on a muted chat`() {
        val asked = mutableListOf<String>()
        val muting = actions(lockAvailable = true).copy(mute = { asked += it.conversation.id })
        var muted by mutableStateOf(false)
        host.show { ConversationRowItem(row(muted = muted), muting) }
        assertEquals(listOf("Pin to top", "Rename", "Mute this chat", "Lock this chat", "Delete"), host.labels())
        muted = true
        compose.waitForIdle()
        host.invoke("Unmute this chat")
        assertEquals(listOf("c1"), asked)
    }

    @Test
    fun `Add to home screen is offered when the launcher can take it, and not when it can't`() {
        val asked = mutableListOf<String>()
        val yes = HomeShortcut(supported = { true }, add = { id, done -> asked += id; done(PinRequest.ASKED) })
        host.show { ConversationRowItem(row(), actions(shortcut = yes)) }
        assertEquals(listOf("Pin to top", "Add to home screen", "Rename", "Delete"), host.labels())
        host.invoke("Add to home screen")
        assertEquals(listOf("c1"), asked)
    }

    @Test
    fun `a launcher that can't take shortcuts leaves the action out`() {
        val no = HomeShortcut(supported = { false }, add = { _, _ -> })
        host.show { ConversationRowItem(row(), actions(shortcut = no)) }
        assertEquals(listOf("Pin to top", "Rename", "Delete"), host.labels())
    }

    @Test
    fun `Delete and Pin call the row's handlers with that row`() {
        val pins = mutableListOf<String>()
        val deletes = mutableListOf<String>()
        host.show { ConversationRowItem(row(), actions(pins, deletes)) }
        host.invoke("Pin to top")
        host.invoke("Delete")
        assertEquals(listOf("c1"), pins)
        assertEquals(listOf("c1"), deletes)
    }

    @Test
    fun `while chats are being selected the row has no actions`() {
        host.show { ConversationRowItem(row(), actions(), showMenuButton = true, selection = RowSelection(selecting = true, selected = false) {}) }
        assertFalse(host.hasAny())
    }

    @Test
    fun `a row whose long-press selects and that shows no menu button has no actions`() {
        host.show { ConversationRowItem(row(), actions(), showMenuButton = false, selection = RowSelection(selecting = false, selected = false) {}) }
        assertFalse(host.hasAny())
    }

    @Test
    fun `with a menu button, a row in a selectable list keeps its actions until selecting starts`() {
        host.show { ConversationRowItem(row(), actions(), showMenuButton = true, selection = RowSelection(selecting = false, selected = false) {}) }
        assertEquals(listOf("Pin to top", "Rename", "Delete"), host.labels())
    }
}
