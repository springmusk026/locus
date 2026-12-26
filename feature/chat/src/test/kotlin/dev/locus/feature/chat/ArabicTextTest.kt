package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import dev.locus.core.agent.QuotedReplies
import dev.locus.core.agent.MemoryChange
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.model.ProposedPlan
import dev.locus.core.model.QuoteOrigin
import dev.locus.core.model.ScheduleIntervals
import dev.locus.core.model.TaskProposal
import dev.locus.core.model.TodoItem
import dev.locus.core.model.TodoStatus
import dev.locus.core.ui.MemoryChangeRows
import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitOption
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.agent.SideExchange
import dev.locus.core.data.agent.SideThread
import dev.locus.core.ui.QuestionCard
import dev.locus.feature.chat.agents.ExternalChatActions
import dev.locus.feature.chat.agents.ExternalChatHeader
import dev.locus.feature.chat.agents.ExternalChatScreen
import dev.locus.feature.chat.agents.ExternalQuestionActions
import dev.locus.feature.chat.agents.ExternalQuestionCard
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Messages in Arabic and English, in both an English and an Arabic app: each block reads by its own text (#974). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h1400dp-mdpi")
class ArabicTextTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val host = A11yHost(compose)

    @Before fun setUp() = host.register()

    @After fun tearDown() = host.close()

    private class Shown(val text: String, val layout: TextLayoutResult, val at: Rect) {
        val rtl get() = layout.getParagraphDirection(0) == ResolvedTextDirection.Rtl

        /**
         * [rtl] by its own words. A plain text's result is made again without the screen's direction, so for one whose
         * style names none, [rtl] says nothing about what was drawn.
         */
        val rtlByItself get() = rtl && layout.layoutInput.style.textDirection != TextDirection.Unspecified

        /** Where the first line's ink starts and ends on the screen. */
        val left get() = at.left + layout.getLineLeft(0)
        val right get() = at.left + layout.getLineRight(0)
    }

    private fun show(direction: LayoutDirection, content: @Composable () -> Unit): List<Shown> {
        host.show { CompositionLocalProvider(LocalLayoutDirection provides direction) { content() } }
        compose.waitForIdle()
        return compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes().flatMap(::texts)
    }

    private fun texts(node: SemanticsNode): List<Shown> {
        val out = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(out)
        return out.map { Shown(it.layoutInput.text.text, it, node.boundsInRoot) }
    }

    private fun List<Shown>.of(part: String) = first { part in it.text }

    private val header = ExternalChatHeader("شغّل الاختبارات", AgentCatalog.builtIn.first { it.id == "claude-acp" }, ExternalWhere.Phone(""))

    private val both = LayoutDirection.entries

    @Test
    fun `each paragraph reads by its own text, whatever the app's language`() = both.forEach { app ->
        val shown = show(app) { AssistantMarkdown("مرحبا، هذا Locus.\n\nHello from Locus.\n\n## عنوان") }
        assertEquals(listOf(true, false, true), listOf("مرحبا", "Hello", "عنوان").map { shown.of(it).rtl }, "$app")
        assertTrue(shown.of("مرحبا").left > shown.of("Hello").left, "Arabic is at the right: $app")
        host.close()
    }

    /** Short ones too: a heading or a quote as wide as its words would stay on the app's side. */
    @Test
    fun `short headings and quotes start at the page's edge on their own side`() = both.forEach { app ->
        val shown = show(app) { AssistantMarkdown("## عنوان\n\n## Title\n\n> اقتباس\n\n> Quoted\n\nنص\n\nText") }
        for (arabic in listOf("عنوان", "اقتباس", "نص")) assertTrue(shown.of(arabic).right > 330f, "$arabic at ${shown.of(arabic).right}: $app")
        for (english in listOf("Title", "Quoted", "Text")) assertTrue(shown.of(english).left < 30f, "$english at ${shown.of(english).left}: $app")
        host.close()
    }

    @Test
    fun `a list's markers are on the side its text starts, and one English item stays in line`() = both.forEach { app ->
        val shown = show(app) { AssistantMarkdown("1. افتح الإعدادات\n2. Restart the phone\n3. جرّب مرة أخرى\n") }
        val arabic = shown.of("افتح")
        val english = shown.of("Restart")
        assertTrue(shown.first { it.text.trim().startsWith("1") }.left >= arabic.right - 1f, "the marker is right of the text: $app")
        assertTrue(!english.rtl)
        assertEquals(arabic.right, english.right, 2f, "$app")
        host.close()
    }

    @Test
    fun `an English list in an Arabic app keeps its markers at the left`() {
        val shown = show(LayoutDirection.Rtl) { AssistantMarkdown("- First thing\n- Second thing\n") }
        val item = shown.of("First")
        assertTrue(shown.first { it.text.trim() in setOf("•", "◦", "▪") }.right <= item.left + 1f)
    }

    @Test
    fun `an Arabic table starts at the right, an English one at the left`() = both.forEach { app ->
        val arabic = show(app) { AssistantMarkdown("| الاسم | الحجم |\n|---|---|\n| ملف | 12 |") }
        assertTrue(arabic.of("الاسم").left > arabic.of("الحجم").right, "$app")
        host.close()
        val english = show(app) { AssistantMarkdown("| Name | Size |\n|---|---|\n| File | 12 |") }
        assertTrue(english.of("Name").right < english.of("Size").left, "$app")
        host.close()
    }

    @Test
    fun `a code block under Arabic text starts at the left`() {
        val shown = show(LayoutDirection.Rtl) { AssistantMarkdown("شغّل هذا:\n\n```sh\n./gradlew test # تشغيل\n```\n") }
        val code = shown.of("./gradlew")
        assertTrue(!code.rtl)
        assertTrue(code.left < 60f, "${code.left}")
    }

    @Test
    fun `a message the user wrote reads by its own words`() = both.forEach { app ->
        val shown = show(app) { UserBubble("شغّل npm test من فضلك.", emptyList(), onEdit = {}) }
        assertTrue(shown.of("شغّل").rtl, "$app")
        host.close()
        assertTrue(!show(app) { UserBubble("Run the tests.", emptyList(), onEdit = {}) }.of("Run").rtl, "$app")
        host.close()
    }

    /** A row's words keep to the row's side, and end with their full stop at the left as Arabic does. */
    private fun assertRightToLeft(content: @Composable () -> Unit, vararg words: String) {
        val shown = show(LayoutDirection.Ltr, content)
        words.forEach { assertTrue(shown.of(it).rtlByItself, "$it in an English app") }
        host.close()
    }

    @Test
    fun `a question, its choices and the box for an answer read by their own words`() {
        assertRightToLeft({
            QuestionCard(UserQuestion("c", "q", "أي قاعدة بيانات (v2)؟", options = listOf("الأولى (سريعة).", "الثانية."), multi = true), onAnswer = { _, _ -> })
        }, "أي قاعدة", "الأولى", "الثانية")
        val field = AcpElicitField.Choice("db", "قاعدة البيانات (v2).", options = listOf(AcpElicitOption("pg", "الأولى (سريعة).", "تعمل كخادم."), AcpElicitOption("s", "الثانية.")))
        val asked = ExternalQuestion(1, AcpElicitation(AcpElicitation.Mode.FORM, "اختر واحدة.", sessionId = "s", fields = listOf(field)))
        assertRightToLeft({ ExternalQuestionCard(asked, "Claude", ExternalQuestionActions()) }, "اختر", "قاعدة", "الأولى", "تعمل", "الثانية")
    }

    @Test
    fun `quotes waiting in the composer and sent read by their own words`() {
        val quote = QuotedReplies.passage("احفظ الصفحة (v2).", QuoteOrigin.NONE)!!.copy(comment = "لماذا؟")
        assertRightToLeft({ QuoteCard(quote, null, onOpen = {}, onRemove = {}) }, "احفظ", "لماذا")
        assertRightToLeft({ SentQuotes(listOf(quote)) }, "احفظ")
    }

    @Test
    fun `a plan, the steps of a task and a task draft read by their own words`() {
        val plan = ChatItem.Plan("p", ProposedPlan("انقل الخادم (v2).", listOf("انسخ الملفات.")), PlanStatus.Waiting)
        assertRightToLeft({ PlanCard(plan, actionable = true, onApprove = {}, onEdit = {}, onCancel = {}) }, "انقل", "انسخ")
        assertRightToLeft({ TodoRow(TodoItem("شغّل الاختبارات (v2).", TodoStatus.IN_PROGRESS), running = false) }, "شغّل")
        val draft = ChatItem.TaskDraft("a", "a", TaskProposal("الطقس (صباحًا).", "أخبرني عن الطقس.", ScheduleIntervals.DAILY.minutes, null))
        assertRightToLeft({ TaskDraftCard(draft, state = TaskDraftState.Waiting) }, "الطقس (", "أخبرني")
    }

    @Test
    fun `a side answer reads the right way while it's written, not only once it's done`() = listOf(false, true).forEach { done ->
        val thread = SideThread(listOf(SideExchange("s", "كم الحجم؟", "نحو 2 MB.", done = done)), open = true)
        val shown = show(LayoutDirection.Ltr) { SideQuestionCard(thread, running = true, onDismiss = {}, onClear = {}) }
        assertTrue(shown.of("كم").rtlByItself && shown.of("نحو").rtlByItself)
        assertTrue(shown.of("نحو").right > 300f, "at the right, done $done: ${shown.of("نحو").right}")
        host.close()
    }

    @Test
    fun `a note a chat asks to save reads by its own words, each line on its side`() {
        val note = MemoryChange(MemoryChange.Kind.NEW, "الشاي", summary = "يحب الشاي (الأخضر).", content = "يحب الشاي (الأخضر).\nNo sugar.")
        val shown = show(LayoutDirection.Ltr) { MemoryChangeRows(note) }
        assertTrue(shown.last { "يحب" in it.text }.let { it.rtlByItself && it.right > 300f })
        host.close()
    }

    /** A coding agent's chat is drawn by its own screen, from the same parts. */
    @Test
    fun `a coding agent's chat reads by its own words, and its box too`() {
        val items = listOf(ExternalItem.User("u", "شغّل npm test من فضلك.", at = 0L), ExternalItem.Agent("a", "انتهت الاختبارات.\n\nAll passed.\n\n1. افتح الملف"))
        val state = ExternalChatState(phase = ExternalPhase.Ready, transcript = ExternalTranscript(items = items))
        val shown = show(LayoutDirection.Ltr) { ExternalChatScreen(header, true, state, emptyMap(), null, ExternalChatActions(), initialText = "سؤال جديد.") }
        for (arabic in listOf("شغّل", "انتهت", "افتح", "سؤال")) assertTrue(shown.of(arabic).rtlByItself, arabic)
        assertTrue(shown.of("انتهت").right > 330f)
        assertTrue(!shown.of("All passed").rtl)
        assertTrue(shown.first { it.text.trim().startsWith("1") }.left >= shown.of("افتح").right - 1f)
    }

    @Test
    fun `the message box follows what is typed in it`() {
        val shown = show(LayoutDirection.Ltr) {
            LocusComposer(text = "مرحبا، شغّل npm test.", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {})
        }
        assertTrue(shown.of("مرحبا").rtlByItself)
    }

    @Test
    fun `a reply shared as a picture reads as it does in the chat`() {
        val shown = show(LayoutDirection.Ltr) { ShareMarkdown("مرحبا، هذا Locus.\n\nHello.\n\n- بند") }
        assertEquals(listOf(true, false, true), listOf("مرحبا", "Hello", "بند").map { shown.of(it).rtl })
        assertTrue(shown.of("مرحبا").right > 330f)
    }

    @Test
    fun `a quote leaves the marks around code behind`() {
        assertEquals("شغّل ls الآن", QuoteText.tidy("شغّل \u2066ls\u2069 الآن"))
    }

    @Test
    fun `an exported paragraph in Arabic starts at the right, code never does`() {
        val blocks = listOf(PdfBlock("مرحبا يا Locus كيف الحال", PdfStyle.Body), PdfBlock("Hello مرحبا", PdfStyle.Body), PdfBlock("مرحبا = 1", PdfStyle.Code))
        val lines = PdfLayout.paginate(blocks, width = 50f, height = 900f) { t, _ -> t.length * 5f }.single()
        val arabic = lines.takeWhile { "Hello" !in it.text }
        assertTrue(arabic.size > 1 && arabic.any { it.text.startsWith("Locus") }, "a line starting with a Latin word: ${arabic.map { it.text }}")
        assertTrue(arabic.all { it.rtl })
        assertTrue(lines.drop(arabic.size).none { it.rtl })
        // List items, headings and who speaks too, each on its own.
        val chat = PdfLayout.paginate(PdfLayout.blocks("**أنت:**\n\n## عنوان\n\n1. افتح الملف\n2. Restart"), width = 500f, height = 900f) { t, _ -> t.length * 5f }.single()
        assertEquals(listOf(true, true, true, false), chat.map { it.rtl })
    }
}
