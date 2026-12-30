package dev.locus.feature.chat

import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.Part
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** The one line a turn's work folds to (docs/design/chat-steps.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WorkLineTest {
    private var n = 0

    private fun call(name: String, args: String = "{}", error: Boolean = false, decision: ApprovalDecision? = null, done: Boolean = true): ChatItem.ToolCall {
        val key = "m:${n++}"
        return ChatItem.ToolCall(key, name, args, if (done) Part.ToolResult(key, name, "ok", isError = error, decision = decision) else null)
    }

    private fun line(vararg calls: ChatItem.ToolCall) = workLine(testResources, workOf(calls.toList()), calls.size)

    private fun path(p: String) = """{"path":"$p"}"""

    @Test
    fun `it says what was done, a file once however often it was edited`() {
        assertEquals(
            "Read 1 file, changed 2 files, ran 2 commands",
            line(call("read_file", path("a")), call("edit_file", path("a")), call("edit_file", path("a")), call("write_file", path("b")), call("run_command", """{"command":"npm test"}"""), call("run_command", """{"command":"npm test"}""")),
        )
        assertEquals("Searched the web, read 2 web pages", line(call("web_search"), call("web_read", """{"url":"https://a"}"""), call("web_read", """{"url":"https://b"}""")))
    }

    @Test
    fun `three kinds are named, what changed something first, and the rest counted`() {
        assertEquals(
            "Read 1 file, changed 1 file, ran 1 command, 3 other steps",
            line(call("read_file", path("a")), call("edit_file", path("a")), call("run_command"), call("web_search"), call("set_reminder"), call("set_reminder")),
        )
    }

    @Test
    fun `looking for the files is part of the work, not a step to count beside it`() {
        assertEquals("Read 1 file, changed 1 file", line(call("list_files"), call("search_files"), call("read_file", path("a")), call("edit_file", path("a"))))
    }

    @Test
    fun `what was declined, failed or hasn't ended isn't said to be done, but a command that failed still ran`() {
        assertEquals(
            "Ran 1 command",
            line(call("edit_file", path("a"), error = true), call("write_file", path("b"), error = true, decision = ApprovalDecision.USER_DENIED), call("read_file", path("c"), done = false), call("run_command", error = true)),
        )
    }

    @Test
    fun `with nothing to name it counts the steps`() {
        assertEquals("3 steps", line(call("list_files", done = false), call("list_files"), call("find_files")))
    }
}
