package dev.locus.core.data.device

import dev.locus.core.agent.AgentConfig
import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.llm.AssistantTurn
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.Part
import dev.locus.core.model.ToolPolicy
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.DayOfWeek
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * device_timer and device_alarm through the real agent loop, against a fake Clock: when they run at once, when Locus
 * asks first, and which values are refused (docs/design/phone-integrations.md, "Timers and alarms").
 */
class ClockToolsTest {
    private val clock = mutableListOf<ClockRequest>()
    private var answer = AppAnswer.ASKED
    private val ask: suspend (ClockRequest) -> AppAnswer = { r -> answer.also { if (it == AppAnswer.ASKED) clock += r } }

    private fun timer(seconds: String = "600") = Part.ToolCall("k1", "device_timer", """{"seconds":$seconds}""")
    private fun alarm(args: String) = Part.ToolCall("k1", "device_alarm", args)

    private suspend fun run(
        vararg turns: AssistantTurn,
        gate: Gate = Gate(allow = false),
        config: AgentConfig = AgentConfig(),
        policy: ToolPolicy? = null,
    ): Store = runTools(listOf(TimerTool(ask), AlarmTool(ask)), "Set a timer for ten minutes", turns.toList(), gate, config, policy)

    @Test
    fun `asked for in the chat it runs at once, and the result never claims it is set`() = runTest {
        val gate = Gate(allow = false)
        val store = run(turn(timer()), gate = gate)
        assertEquals(listOf<ClockRequest>(ClockRequest.Timer(600)), clock)
        assertTrue(gate.asked.isEmpty())
        assertEquals(ApprovalDecision.AUTO_ALLOWED, store.result.decision)
        assertTrue(store.result.content.startsWith("Asked Clock for a timer of 10 minutes."), store.result.content)
        assertTrue("never that it is set" in store.result.content, store.result.content)
    }

    @Test
    fun `after a web page it asks first, and a no sets nothing`() = runTest {
        val gate = Gate(allow = false)
        val store = run(turn(Part.ToolCall("k0", "web_read", "{}")), turn(alarm("""{"hour":3,"minute":0}""")), gate = gate)
        val card = gate.asked.single()
        assertTrue(ApprovalFlag.TAINTED in card.flags.orEmpty())
        assertTrue(card.summary.startsWith("Ask Clock for an alarm at 03:00"), card.summary)
        assertTrue(clock.isEmpty())
        assertEquals(ApprovalDecision.USER_DENIED, store.result.decision)
    }

    @Test
    fun `a helper's timer asks first, even with the tool set to Allow`() = runTest {
        val gate = Gate(allow = true)
        run(turn(timer()), gate = gate, config = AgentConfig(depth = 1), policy = ToolPolicy.ALLOW)
        assertTrue(ApprovalFlag.MUST_CONFIRM in gate.asked.single().flags.orEmpty())
        assertEquals(1, clock.size)
    }

    @Test
    fun `the user's own Ask and Deny win in a plain chat and in a helper`() = runTest {
        for (depth in 0..1) {
            val gate = Gate(allow = false)
            run(turn(timer()), gate = gate, config = AgentConfig(depth = depth), policy = ToolPolicy.ASK)
            assertEquals(1, gate.asked.size)
            val denied = run(turn(timer()), gate = gate, config = AgentConfig(depth = depth), policy = ToolPolicy.DENY)
            assertEquals(ApprovalDecision.POLICY_DENIED, denied.result.decision)
            assertEquals(1, gate.asked.size)
        }
        assertTrue(clock.isEmpty())
    }

    @Test
    fun `a background run that can't propose is refused`() = runTest {
        val store = run(turn(timer()), config = AgentConfig(readOnly = true, unattended = true))
        assertEquals(ApprovalDecision.POLICY_DENIED, store.result.decision)
        assertTrue(clock.isEmpty())
    }

    @Test
    fun `nonsense values are refused with why, before anyone is asked`() = runTest {
        val gate = Gate(allow = true)
        val cases = listOf(
            timer("0") to "at least 1 second",
            timer("-5") to "at least 1 second",
            timer("144000") to "at most 24 hours",
            alarm("""{"hour":24,"minute":0}""") to "0 to 23",
            alarm("""{"hour":7,"minute":60}""") to "0 to 59",
            alarm("""{"hour":7,"minute":0,"days":"mon,funday"}""") to "\"funday\" isn't one",
            alarm("""{"hour":7,"minute":0,"days":"m"}""") to "\"m\" isn't one",
        )
        for ((call, why) in cases) {
            val result = run(turn(call), gate = gate, policy = ToolPolicy.ASK).result
            assertTrue(result.isError && why in result.content, "${call.argumentsJson}: ${result.content}")
        }
        assertTrue(gate.asked.isEmpty())
        assertTrue(clock.isEmpty())
    }

    @Test
    fun `the edges go through, and days are read in any order`() = runTest {
        run(turn(timer("1")))
        run(turn(timer("86400")))
        val store = run(turn(alarm("""{"hour":0,"minute":5,"days":"Friday, mon mon","label":" Gym "}""")))
        assertEquals(
            listOf(ClockRequest.Timer(1), ClockRequest.Timer(86_400), ClockRequest.Alarm(0, 5, listOf(DayOfWeek.MONDAY, DayOfWeek.FRIDAY), "Gym")),
            clock,
        )
        assertTrue("alarm at 00:05, repeating on Mon, Fri" in store.result.content, store.result.content)
    }

    @Test
    fun `no clock app and Locus off screen are failures that say nothing was set`() = runTest {
        for (a in listOf(AppAnswer.NO_APP, AppAnswer.NOT_ON_SCREEN)) {
            answer = a
            val result = run(turn(timer())).result
            assertTrue(result.isError)
            assertTrue("othing was set" in result.content, result.content)
            assertFalse("Asked Clock" in result.content)
        }
    }
}
