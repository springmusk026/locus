package dev.locus.feature.chat.voice

import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.VoicePause
import dev.locus.core.model.VoiceSettings
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Barge-in by voice in Chinese and Japanese, what it never does over an approval, and a recognizer that is busy meanwhile. */
class VoiceUnspacedTest {
    private class Ears : VoiceEars {
        var listens = 0
        override fun listen() { listens++ }
        override fun stop() = Unit
        override fun cancel() = Unit
    }

    private class Mouth : VoiceMouth {
        var last = "" to 0
        override fun speak(text: String, id: Int) { last = text to id }
        override fun stop() = Unit
    }

    private class Agent : VoiceAgent {
        val sent = mutableListOf<String>()
        val answers = mutableListOf<Boolean>()
        override fun send(text: String) { sent += text }
        override fun answer(callId: String, approved: Boolean) { answers += approved }
    }

    private var clock = 0L
    private val ears = Ears()
    private val mouth = Mouth()
    private val agent = Agent()

    private val chinese = VoiceWords(
        askPrompt = "%1\$s。请说允许或拒绝。",
        locusWants = "Locus 想要：%1\$s",
        confirmPrompt = "要允许，请说确认。或者说不。",
        answers = VoiceAnswers() + VoiceAnswers(setOf("允许", "同意", "可以"), emptySet(), setOf("确认"), setOf("不", "拒绝"), setOf("不")),
    )

    private fun session() = VoiceSession(ears, mouth, agent, { clock }, VoiceSettings(pause = VoicePause.QUICK, spokenStatus = false), chinese)

    /** A session that is saying [reply]. */
    private fun saying(reply: String) = session().apply {
        start()
        heard("你好")
        onAgent(VoiceAgentView(running = true))
        onAgent(VoiceAgentView(replyKey = "r1", replyText = reply))
        assertIs<VoicePhase.Speaking>(phase.value)
    }

    @Test
    fun `speaking Chinese over a reply interrupts it, its own voice doesn't`() {
        val s = saying("今天巴黎的天气晴朗，最高气温二十度，适合出门散步。")
        for (echo in listOf("今天巴黎的天气晴朗", "巴黎的天气，晴朗最高气温", "今天巴黎的天汽晴朗最高气温二时度", "散步", "嗯嗯")) {
            s.heardPartial(echo)
            assertIs<VoicePhase.Speaking>(s.phase.value, echo)
        }
        s.heardPartial("那伦敦的天气呢")
        assertEquals(VoicePhase.Listening("那伦敦的天气呢", ListenFor.MESSAGE), s.phase.value)
        s.heard("那伦敦的天气呢")
        assertEquals("那伦敦的天气呢", agent.sent.last())
    }

    @Test
    fun `characters and words count together, and names in the reply aren't new`() {
        assertTrue(BargeIn.interruptsUnspaced("打开Chrome吧", "我已经改好了代码"))
        assertTrue(BargeIn.interruptsUnspaced("ちょっと待って", "今日は晴れです"))
        assertTrue(BargeIn.interruptsUnspaced("what about London", "今天天气很好"))
        assertFalse(BargeIn.interruptsUnspaced("我用了 docker 和 redis", "我用了Docker和Redis来部署"))
        assertFalse(BargeIn.interruptsUnspaced("好的", "我已经改好了代码"))
        assertFalse(BargeIn.interruptsUnspaced("", "我已经改好了代码"))
        assertFalse(BargeIn.interruptsUnspaced("weather in Paris okay", "The weather in Paris is sunny."))
    }

    @Test
    fun `a number the recognizer writes another way isn't new`() {
        for ((saying, echo) in listOf(
            "会议在3月15日下午2点30分开始。" to "会议在三月十五日下午两点三十分开始",
            "会议在3月15日14:30开始。" to "会议在三月十五日十四点三十分开始",
            "今天最高二十度，最低十度。" to "今天最高20度最低10度",
            "今天最高25度。" to "今天最高二十五度",
            "完成了百分之三十五，还剩3.5天" to "完成了35%还剩三点五天",
            "日期是2026-03-15" to "日期是二零二六年三月十五日",
        )) {
            assertFalse(BargeIn.interruptsUnspaced(echo, saying), echo)
            val s = saying(saying)
            s.heardPartial(echo)
            assertIs<VoicePhase.Speaking>(s.phase.value, echo)
        }
        // Someone else's words with a number in them still count.
        assertTrue(BargeIn.interruptsUnspaced("改成下周三下午5点吧", "会议在3月15日开始"))
        assertTrue(BargeIn.interruptsUnspaced("what about 20 people", "今天二十度"))
        assertTrue(BargeIn.interruptsUnspaced("20 30", "It is sunny today"))
    }

    @Test
    fun `over a question both rules must hold, so its own voice isn't the answer`() {
        val s = session()
        s.onAgent(VoiceAgentView(running = true, questionId = "q1", question = "您想预订哪一天的会议室？"))
        s.start()
        for (heard in listOf("您想预定哪亿天德会易是", "明天下午三点的会议室", "星期五下午可以")) {
            s.heardPartial(heard)
            s.heard(heard)
            assertIs<VoicePhase.Speaking>(s.phase.value, heard)
        }
        assertEquals(emptyList(), agent.sent)
        s.spoken(mouth.last.second)
        s.heard("星期五下午可以")
        assertEquals(listOf("星期五下午可以"), agent.sent)
    }

    @Test
    fun `over an approval's prompt nothing unspaced is taken for an answer`() {
        val s = session()
        s.start()
        s.onAgent(VoiceAgentView(running = true, approval = ApprovalRequest("chat", "c1", "run_command", ToolRisk.EXECUTE, "运行 ls", "{}", flags = emptySet(), lineSaysAll = true)))
        for (heard in listOf("请说允许或拒绝", "请说，允许", "运行，请说，允许或", "允许", "可以可以可以", "我同意这个请允许", "确认确认确认")) {
            s.heardPartial(heard)
            s.heard(heard)
            assertIs<VoicePhase.Speaking>(s.phase.value, heard)
        }
        // A number put into its own words doesn't make them someone else's.
        val prompt = VoicePhase.Speaking("把第一份报告发给张三。请说允许或拒绝。", SpeechKind.PROMPT)
        assertFalse(BargeIn.heardOver("请1说2允3许，4或5拒6绝", prompt, stopWords = false, chinese))
        s.spoken(mouth.last.second)
        s.heard("允许")
        assertEquals(chinese.confirmPrompt, mouth.last.first)
        for (heard in listOf("请说确认", "允许，请说，确认", "请说，确认", "确认", "我现在确认这个")) {
            s.heardPartial(heard)
            s.heard(heard)
            assertIs<VoicePhase.Speaking>(s.phase.value, heard)
        }
        assertEquals(emptyList(), agent.answers)
    }

    @Test
    fun `a recognizer that stays busy during a reply is tried once more after a moment, then left alone`() {
        val s = saying("今天天气很好。")
        val before = ears.listens
        s.hearFailed(HearError.Busy)
        assertEquals(before, ears.listens, "not at once: it would only be busy again")
        s.tick()
        assertEquals(before, ears.listens)
        clock += VoiceSession.TICK_MS
        s.tick()
        assertEquals(before + 1, ears.listens)
        repeat(20) {
            s.hearFailed(HearError.Busy)
            clock += VoiceSession.TICK_MS
            s.tick()
        }
        assertEquals(before + 1, ears.listens)
        assertIs<VoicePhase.Speaking>(s.phase.value)
        // The next thing said has its own.
        s.spoken(mouth.last.second)
        assertIs<VoicePhase.Listening>(s.phase.value)
    }

    @Test
    fun `a recognizer that worked in between gets another try`() {
        val s = saying("今天天气很好。")
        repeat(3) {
            s.hearFailed(HearError.Busy)
            clock += VoiceSession.TICK_MS
            val before = ears.listens
            s.tick()
            assertEquals(before + 1, ears.listens)
            s.hearFailed(HearError.NoSpeech)
            assertEquals(before + 2, ears.listens)
        }
    }

    @Test
    fun `the try after a busy recognizer is dropped once the voice stops`() {
        val s = saying("今天天气很好。")
        s.hearFailed(HearError.Busy)
        s.focusLost(transient = false)
        val before = ears.listens
        clock += VoiceSession.TICK_MS
        s.tick()
        assertEquals(before, ears.listens)
    }
}
