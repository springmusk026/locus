package dev.locus.feature.chat.voice

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.ToolRisk
import dev.locus.feature.chat.SpeechText
import dev.locus.feature.chat.SpeechWords
import dev.locus.feature.chat.speechWords
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Voice mode says its own words in the app's language (docs/design/voice-mode.md): the English strings
 * say exactly what [VoiceWords] and [SpeechWords] say (the words VoiceSessionTest and SpeechTextTest
 * check), every language has its own, and an approval is answered in the words the screen asks for.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceWordsTest {

    private fun resources(tag: String): Resources {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
        return context.createConfigurationContext(config).resources
    }

    private val english = voiceWords(resources("en-US"))
    private val spanish = voiceWords(resources("es"))
    private val portuguese = voiceWords(resources("pt-BR"))
    private val chinese = voiceWords(resources("zh-Hans-CN"))
    private val arabic = voiceWords(resources("ar"))

    @Test
    fun englishStringsSayTheWordsVoiceModeAlwaysSaid() {
        val defaults = VoiceWords()
        // The lambdas word tools and approval lines from resources; everything else is the same text.
        assertEquals(defaults, english.copy(activity = defaults.activity, approvalLine = defaults.approvalLine))
        assertEquals(SpeechWords(), speechWords(resources("en-US")))
        assertEquals("Running a command", english.activity("run_command"))
    }

    @Test
    fun everyLanguageHasItsOwnWords() {
        for (words in listOf(spanish, portuguese, chinese, arabic)) {
            assertNotEquals(VoiceWords().tapToTalk, words.tapToTalk)
            assertNotEquals(VoiceWords().confirmPrompt, words.confirmPrompt)
            assertNotEquals(VoiceWords().activity("web_search"), words.activity("web_search"))
            assertNotEquals(SpeechWords().code, words.speech.code)
        }
        assertEquals("Toca para hablar", spanish.tapToTalk)
        assertEquals("Bloque de código.", SpeechText.prepare("```\nls\n```", spanish.speech))
    }

    @Test
    fun approvalsAreAnsweredInTheAppsLanguageAndInEnglish() {
        fun said(words: VoiceWords, heard: String, confirming: Boolean = false) = VoiceApprovals.parse(heard, confirming, words.answers)
        // Spanish: the screen says "permitir", then "confirmar", or "rechazar".
        assertEquals(VoiceReply.ALLOW, said(spanish, "Permitir"))
        assertEquals(VoiceReply.ALLOW, said(spanish, "sí"))
        assertEquals(VoiceReply.CONFIRM, said(spanish, "confirmar", confirming = true))
        assertEquals(VoiceReply.UNCLEAR, said(spanish, "sí", confirming = true))
        assertEquals(VoiceReply.DENY, said(spanish, "rechazar"))
        assertEquals(VoiceReply.DENY, said(spanish, "no permitir"))
        assertEquals(VoiceReply.DENY, said(spanish, "no confirmar", confirming = true))
        assertEquals(VoiceReply.UNCLEAR, said(spanish, "sí no"))
        assertEquals(VoiceReply.ALLOW, said(spanish, "allow"))
        // Portuguese, with or without the accent the recognizer writes.
        assertEquals(VoiceReply.ALLOW, said(portuguese, "permitir"))
        assertEquals(VoiceReply.DENY, said(portuguese, "não"))
        assertEquals(VoiceReply.DENY, said(portuguese, "nao permitir"))
        assertEquals(VoiceReply.CONFIRM, said(portuguese, "Confirmar", confirming = true))
        // Chinese is written without spaces: the words count where they are, and a negation still wins.
        assertEquals(VoiceReply.ALLOW, said(chinese, "允许"))
        assertEquals(VoiceReply.CONFIRM, said(chinese, "确认", confirming = true))
        assertEquals(VoiceReply.DENY, said(chinese, "不允许"))
        assertEquals(VoiceReply.DENY, said(chinese, "不确认", confirming = true))
        assertEquals(VoiceReply.DENY, said(chinese, "拒绝"))
        assertEquals(VoiceReply.UNCLEAR, said(chinese, "允许", confirming = true))
    }

    @Test
    fun approvalsAreAnsweredInArabic() {
        fun said(heard: String, confirming: Boolean = false) = VoiceApprovals.parse(heard, confirming, arabic.answers)
        // The very words the screen asks for, also without the hamza or with the vowel marks a recognizer may write.
        for (yes in listOf("سماح", "السماح", "نعم", "موافق", "أوافق", "اوافق", "نَعَم", "نعم، من فضلك", "allow")) assertEquals(VoiceReply.ALLOW, said(yes), yes)
        for (yes in listOf("تأكيد", "تاكيد", "أؤكد", "confirm")) assertEquals(VoiceReply.CONFIRM, said(yes, confirming = true), yes)
        for (no in listOf("رفض", "لا", "لا تسمح", "لا أوافق", "لن أوافق", "لست موافق", "غير موافق", "غير مسموح", "عدم السماح", "مش موافق", "مو موافق", "إلغاء")) {
            assertEquals(VoiceReply.DENY, said(no), no)
            assertEquals(VoiceReply.DENY, said(no, confirming = true), no)
        }
        // A plain yes never confirms, and a word this doesn't know is asked about again.
        for (unclear in listOf("نعم", "سماح", "موافق")) assertEquals(VoiceReply.UNCLEAR, said(unclear, confirming = true), unclear)
        // Who, a name, or a question: the same letters as a yes, but not one.
        for (unclear in listOf("من أكد", "من أكد هذا؟", "من أكد ذلك الآن", "من أؤكد", "علي أكد ذلك", "تأكيد؟", "هذا تأكيد؟")) assertEquals(VoiceReply.UNCLEAR, said(unclear, confirming = true), unclear)
        for (unclear in listOf("من موافق", "من موافق على هذا", "علي موافق", "على موافق", "مسموح؟", "هذا مسموح؟", "أسمح بذلك؟", "allow this?")) assertEquals(VoiceReply.UNCLEAR, said(unclear), unclear)
        for (yes in listOf("موافق على ذلك", "أوافق على هذا", "موافق عليه", "من فضلك اسمح به")) assertEquals(VoiceReply.ALLOW, said(yes), yes)
        for (unclear in listOf("نعم لا", "ما أوافق", "موافق بدون إرسال", "نعم لكن غدًا", "أجل الأمر", "ماذا سيحذف")) assertEquals(VoiceReply.UNCLEAR, said(unclear), unclear)
        // What the screen says to say is understood.
        val say = resources("ar").getString(dev.locus.feature.chat.R.string.chat_voice_say)
        val asked = Regex("«(.+?)»").findAll(say).map { it.groupValues[1] }.toList()
        assertEquals(listOf(VoiceReply.ALLOW, VoiceReply.CONFIRM, VoiceReply.DENY), asked.mapIndexed { i, word -> said(word, confirming = i == 1) })
    }

    @Test
    fun arabicPluralsUseAllTheirForms() {
        val editing = dev.locus.feature.chat.agents.agentVoiceWords(resources("ar")).editing
        assertEquals(5, listOf(1, 2, 3, 11, 100).map { n -> editing(n).filterNot { it.isDigit() } }.toSet().size)
    }

    @Test
    fun anApprovalIsSpokenInTheAppsLanguage() {
        val request = ApprovalRequest(
            "chat", "c1", "run_command", ToolRisk.EXECUTE, "Run: ls -la", "{}", flags = emptySet(),
            summaryText = ApprovalLineText(ApprovalPhrase.RUN_COMMAND, "ls -la"),
        )
        assertEquals("Locus wants to: Run: ls -la. Say allow, or deny.", VoiceApprovals.askPrompt(request, english))
        assertEquals("Locus quiere: Ejecutar: ls -la. Di permitir o rechazar.", VoiceApprovals.askPrompt(request, spanish))
        assertEquals("Esto necesita un toque.", VoiceApprovals.tapReason(request.copy(flags = null), spanish))
    }

    @Test
    fun aCodingAgentsWordsAreTheEnglishDefaultsAndEveryLanguageHasItsOwn() {
        val defaults = dev.locus.feature.chat.agents.AgentVoiceWords()
        val en = dev.locus.feature.chat.agents.agentVoiceWords(resources("en-US"))
        assertEquals(defaults, en.copy(editing = defaults.editing, changedFiles = defaults.changedFiles, choices = defaults.choices))
        // The English resource lists say what the defaults say.
        assertEquals(defaults.choices.numbers, en.choices.numbers)
        assertEquals(defaults.choices.ordinals, en.choices.ordinals)
        assertEquals(defaults.choices.fillers, en.choices.fillers)
        for (n in listOf(1, 3)) {
            assertEquals(defaults.editing(n), en.editing(n))
            assertEquals(defaults.changedFiles(n), en.changedFiles(n))
        }
        assertEquals("Editing 3 files", en.editing(3))
        assertEquals("It changed a file; it's on the screen.", en.changedFiles(1))
        for (tag in listOf("es", "pt-BR", "zh-Hans-CN", "ar")) {
            val words = dev.locus.feature.chat.agents.agentVoiceWords(resources(tag))
            assertNotEquals(defaults.permissionTail, words.permissionTail, tag)
            assertNotEquals(defaults.editing(3), words.editing(3), tag)
        }
        assertEquals("Editando 3 archivos", dev.locus.feature.chat.agents.agentVoiceWords(resources("es")).editing(3))
    }

    @Test
    fun stopWordsAreUnderstoodInTheAppsLanguageAndInEnglish() {
        assertEquals(VoiceWords.STOPS, english.stops)
        for (said in listOf("para", "Detente.", "basta", "stop")) kotlin.test.assertTrue(spanish.isStop(said), said)
        for (said in listOf("pare", "Parar!", "cancel")) kotlin.test.assertTrue(portuguese.isStop(said), said)
        for (said in listOf("停止", "停下。", "stop it")) kotlin.test.assertTrue(chinese.isStop(said), said)
        for (said in listOf("توقف", "أوقف", "اوقف", "إيقاف", "توقف، من فضلك")) kotlin.test.assertTrue(arabic.isStop(said), said)
        // A sentence with a stop word in it isn't one.
        kotlin.test.assertFalse(arabic.isStop("أوقف الموسيقى"))
        kotlin.test.assertFalse(spanish.isStop("para mañana"))
        kotlin.test.assertFalse(english.isStop("stop the music"))
        assertEquals("Deteniendo", spanish.stopping)
    }

    @Test
    fun thePermissionPromptNeverEndsWithTheWordThatRefusesIt() {
        for (tag in listOf("en-US", "es", "pt-BR", "zh-Hans-CN", "ar")) {
            val tail = dev.locus.feature.chat.agents.agentVoiceWords(resources(tag)).permissionTail
            val voice = voiceWords(resources(tag))
            val last = tail.split('.', '。').map { it.trim() }.last { it.isNotEmpty() }
            assertNotEquals(VoiceReply.DENY, VoiceApprovals.parse(last, false, voice.answers), "$tag: $tail")
            kotlin.test.assertFalse(voice.isStop(last, polite = true), "$tag: $tail")
        }
    }

    @Test
    fun aChoiceIsPickedByItsNumberInTheAppsLanguage() {
        val request = dev.locus.core.data.acp.AcpElicitation(
            dev.locus.core.data.acp.AcpElicitation.Mode.FORM, "?", sessionId = "s1",
            fields = listOf(
                dev.locus.core.data.acp.AcpElicitField.Choice(
                    "c",
                    options = listOf(
                        dev.locus.core.data.acp.AcpElicitOption("pg", "PostgreSQL"),
                        dev.locus.core.data.acp.AcpElicitOption("sqlite", "SQLite"),
                        dev.locus.core.data.acp.AcpElicitOption("mongo", "MongoDB"),
                    ),
                ),
            ),
        )
        fun picked(tag: String, said: String) =
            dev.locus.feature.chat.agents.voiceFill(request, said, dev.locus.feature.chat.agents.agentVoiceWords(resources(tag)).choices)?.said
        assertEquals("SQLite", picked("es", "la segunda"))
        assertEquals("MongoDB", picked("es", "la tercera opción, por favor"))
        assertEquals("SQLite", picked("es", "dos"))
        assertEquals("SQLite", picked("pt-BR", "a segunda"))
        assertEquals("MongoDB", picked("pt-BR", "três"))
        assertEquals("SQLite", picked("zh-Hans-CN", "第二个"))
        assertEquals("PostgreSQL", picked("zh-Hans-CN", "选第一个"))
        assertEquals("SQLite", picked("ar", "الثاني"))
        assertEquals("SQLite", picked("ar", "الخيار الثاني من فضلك"))
        assertEquals("MongoDB", picked("ar", "ثلاثة"))
        assertEquals("PostgreSQL", picked("ar", "الأول"))
        // English is understood in every language.
        assertEquals("SQLite", picked("es", "the second one"))
        val later = dev.locus.core.data.acp.AcpElicitOption("later", "Más tarde")
        val now = dev.locus.core.data.acp.AcpElicitOption("now", "Ahora")
        kotlin.test.assertNull(dev.locus.feature.chat.agents.matchChoice(listOf(now, later), "ahora no", dev.locus.feature.chat.agents.agentVoiceWords(resources("es")).choices))
    }

    @Test
    fun spanishStopWordsCoverWhatTheScreenAsksForAndPoliteForms() {
        val words = voiceWords(resources("es"))
        for (said in listOf("detente", "Para, por favor.", "por favor detente", "ya basta")) kotlin.test.assertTrue(words.isStop(said), said)
        kotlin.test.assertTrue(resources("es").getString(dev.locus.feature.chat.R.string.chat_voice_listen_stop).contains("detente"))
    }

    @Test
    fun aQuestionIsReadInTheAppsLanguage() {
        val q = dev.locus.core.agent.tools.UserQuestion("chat", "q1", "¿Qué ciudad?", options = listOf("París", "Roma", "Oslo"))
        val state = dev.locus.feature.chat.ChatUiState(run = dev.locus.core.data.agent.RunState(running = true, questions = listOf(q)))
        assertEquals("¿Qué ciudad? Puedes decir París, Roma o Oslo.", voiceView(state, spanish).question)
        assertEquals("¿Qué ciudad? You can say París, Roma, or Oslo.", voiceView(state, english).question)
    }
}
