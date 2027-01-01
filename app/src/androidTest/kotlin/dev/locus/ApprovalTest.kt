package dev.locus

import android.app.Notification
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import dagger.hilt.android.testing.HiltAndroidTest
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.ToolPolicy
import dev.locus.testing.FakeModel
import dev.locus.testing.LocusTest
import dev.locus.testing.answer
import dev.locus.testing.awaitText
import dev.locus.testing.send
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.regex.Pattern

/**
 * A tool set to Ask: the approval card shows in the chat; Allow runs the call, Deny records it. In
 * the background the same request is a notification whose Allow action answers it.
 */
@HiltAndroidTest
class ApprovalTest : LocusTest() {
    @get:Rule(order = 3)
    val compose = createEmptyComposeRule()

    override val toolPolicies = mapOf("write_file" to ToolPolicy.ASK, "move_path" to ToolPolicy.ASK)

    /** One write_file call that needs approval, then a reply. */
    private fun scriptOneWrite() = FakeModel.script { r ->
        if (r.toolResults == 0) FakeModel.toolCall("call_1", "write_file", """{"path":"approved.txt","content":"yes\n"}""")
        else FakeModel.text("Finished.")
    }

    @Test
    fun allowRunsTheCall() {
        val chat = newChat()
        scriptOneWrite()
        launchChat(chat)
        compose.send("Write approved.txt")
        compose.awaitText("Create approved.txt")
        assertFalse("Nothing runs before the answer", workspace.resolve("approved.txt").exists())
        compose.answer("Allow")
        compose.awaitText("Finished.")
        awaitRunEnd(chat)
        assertEquals("yes\n", workspace.resolve("approved.txt").readText())
        assertEquals(ApprovalDecision.USER_APPROVED, decisionFor(chat))
    }

    @Test
    fun denyIsRecorded() {
        val chat = newChat()
        scriptOneWrite()
        launchChat(chat)
        compose.send("Write approved.txt")
        compose.awaitText("Create approved.txt")
        compose.answer("Deny")
        compose.awaitText("Finished.")
        awaitRunEnd(chat)
        assertFalse(workspace.resolve("approved.txt").exists())
        assertEquals(ApprovalDecision.USER_DENIED, decisionFor(chat))
        // The model is told it was denied: the call's result is an error.
        val result = runBlocking { conversations.history(chat) }.flatMap { it.toolResults }.single()
        assertTrue(result.isError)
        assertTrue(FakeModel.requests.last().messages.any { it["role"].toString().contains("tool") })
    }

    /**
     * In the background the request is a notification (AgentService's approval notification, or the
     * Live Update on Android 16+) with Deny and Allow, here for a call its line says whole, short enough for
     * the one line a pop-up has on a small phone; tapping Allow in the shade runs it.
     * Drives SystemUI with UiAutomator, so shade layouts differ by phone; see docs/TESTING.md.
     */
    @Test
    fun allowFromTheNotification() {
        val chat = newChat()
        workspace.resolve("a.txt").writeText("yes\n")
        FakeModel.script { r ->
            if (r.toolResults == 0) FakeModel.toolCall("call_1", "move_path", """{"from":"a.txt","to":"b.txt"}""") else FakeModel.text("Finished.")
        }
        launchChat(chat)
        compose.send("Rename it")
        compose.awaitText("Move a.txt")

        device.pressHome()
        waitUntil("Locus to go to the background") { !appVisible() }
        waitUntil("the approval notification") { approvalNotification() != null }
        val actions = approvalNotification()!!.notification.actions.orEmpty().map { it.title.toString() }
        assertEquals(listOf("Deny", "Allow"), actions)

        device.openNotification()
        try {
            val allow = Pattern.compile("Allow", Pattern.CASE_INSENSITIVE)
            var button = device.wait(Until.findObject(By.text(allow).clickable(true)), 10_000)
            if (button == null) {
                // Collapsed: expand the notification, then look again.
                device.findObject(By.textContains("b.txt"))?.swipe(Direction.DOWN, 1f)
                button = device.wait(Until.findObject(By.text(allow).clickable(true)), 5_000)
            }
            assertNotNull("No Allow action in the notification shade", button)
            button!!.click()
            awaitRunEnd(chat)
        } finally {
            device.pressBack()
        }
        assertEquals("yes\n", workspace.resolve("b.txt").readText())
        assertEquals(ApprovalDecision.USER_APPROVED, decisionFor(chat, "move_path"))
    }

    /**
     * Two chats wait in the background, each with a notification of its own: Allow on one and Deny on the other reach
     * their own chat. The buttons are pressed as the shade presses them, by their intents, so nothing else's is touched.
     * The files' names are short, as above: Allow is there only when one line of a small phone holds the call.
     */
    @Test
    fun eachNotificationAnswersItsOwnChat() {
        val moves = mapOf("first" to newChat("First"), "second" to newChat("Second"))
        val files = mapOf("first" to ("a.txt" to "c.txt"), "second" to ("b.txt" to "d.txt"))
        files.values.forEach { (from, _) -> workspace.resolve(from).writeText("yes\n") }
        FakeModel.script { r ->
            val name = moves.keys.single { it in r.lastUserText }
            if (r.toolResults == 0) FakeModel.toolCall("call_$name", "move_path", files.getValue(name).let { (from, to) -> """{"from":"$from","to":"$to"}""" }) else FakeModel.text("Finished.")
        }
        launchHome()
        moves.forEach { (name, chat) -> runner.send(chat, "Move $name") }
        waitUntil("both chats to ask") { moves.values.all { state(it).approvals.isNotEmpty() } }
        device.pressHome()
        waitUntil("Locus to go to the background") { !appVisible() }

        press("a.txt", "Allow")
        awaitRunEnd(moves.getValue("first"))
        assertTrue(workspace.resolve("c.txt").exists())
        assertEquals("The other chat still waits", 1, state(moves.getValue("second")).approvals.size)
        press("b.txt", "Deny")
        awaitRunEnd(moves.getValue("second"))
        assertFalse(workspace.resolve("d.txt").exists())
        assertEquals(ApprovalDecision.USER_APPROVED, decisionFor(moves.getValue("first"), "move_path"))
        assertEquals(ApprovalDecision.USER_DENIED, decisionFor(moves.getValue("second"), "move_path"))
    }

    /** Presses [button] on the notification that asks about [file]. */
    private fun press(file: String, button: String) {
        fun action() = activeNotifications().filter { file in it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString() }
            .firstNotNullOfOrNull { n -> n.notification.actions.orEmpty().firstOrNull { it.title.toString() == button } }
        waitUntil("$button on the notification about $file") { action() != null }
        action()!!.actionIntent.send()
    }

    /** What a file's write puts in it is only on the card, so the notification has Deny and no Allow. */
    @Test
    fun aWriteIsAllowedInLocusOnly() {
        val chat = newChat()
        scriptOneWrite()
        launchChat(chat)
        compose.send("Write approved.txt")
        compose.awaitText("Create approved.txt")
        device.pressHome()
        waitUntil("Locus to go to the background") { !appVisible() }
        waitUntil("the approval notification") { approvalNotification() != null }
        assertEquals(listOf("Deny"), approvalNotification()!!.notification.actions.orEmpty().map { it.title.toString() })
    }

    /** The approval notification, or the status notification while it carries the approval's actions. */
    private fun approvalNotification() = activeNotifications().firstOrNull { n ->
        n.notification.actions.orEmpty().any { it.title.toString() == "Deny" }
    }

    private fun decisionFor(chat: String, tool: String = "write_file"): ApprovalDecision = runBlocking {
        conversations.observeAudit().first { list -> list.any { it.conversationId == chat && it.toolName == tool } }
            .first { it.conversationId == chat && it.toolName == tool }.decision
    }
}
