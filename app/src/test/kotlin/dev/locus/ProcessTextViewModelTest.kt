package dev.locus

import dev.locus.core.agent.TextAction
import dev.locus.core.agent.TextActionPrompts
import dev.locus.core.data.agent.TextActionEngine
import dev.locus.core.data.agent.TextActionOutcome
import dev.locus.core.designsystem.UiText
import dev.locus.core.linux.EngineText
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.ui.TextActionStep
import dev.locus.core.ui.TranslateLanguage
import kotlinx.coroutines.CompletableDeferred
import org.junit.Rule
import org.junit.Test
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The text-selection sheet's steps (docs/design/everyday-tools.md): an action runs once on the default
 * model and lands on its result, Settings or Retry; Cancel and Back drop a request that is still running.
 */
class ProcessTextViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private class Call(val action: TextAction, val text: String, val language: String?)

    /** Answers each call with what the test completes. */
    private class FakeEngine : TextActionEngine {
        val calls = mutableListOf<Call>()
        var next = CompletableDeferred<TextActionOutcome>()

        override suspend fun run(action: TextAction, text: String, language: String?): TextActionOutcome {
            calls += Call(action, text, language)
            return next.await()
        }
    }

    private val engine = FakeEngine()
    // Built on first use, once the rule has set Main.
    private val vm by lazy { main.own(ProcessTextViewModel(engine)) }

    @Test
    fun `nothing selected closes the sheet`() {
        assertFalse(vm.start("   ", readOnly = false, appLanguage = Locale.ENGLISH))
        assertFalse(vm.start(null, readOnly = false, appLanguage = Locale.ENGLISH))
        assertNull(vm.ui.value)
    }

    @Test
    fun `starts on the actions, translating into the app's language, and keeps its state when started again`() {
        assertTrue(vm.start(" Hola, mundo ", readOnly = false, appLanguage = Locale.forLanguageTag("es")))
        val ui = vm.ui.value!!
        assertEquals("Hola, mundo", ui.selection.text)
        assertEquals(TextActionStep.Choose, ui.step)
        assertEquals(TranslateLanguage("es"), ui.language)
        assertEquals(TranslateLanguage("es"), ui.languages.first())
        assertEquals(1, ui.languages.count { Locale.forLanguageTag(it.tag).language == "es" })
        assertTrue(ui.editable)
        assertTrue(ui.canReplace)
        // After a rotation the activity starts it again: the first selection stays.
        vm.pickLanguage()
        assertTrue(vm.start("other", readOnly = true, appLanguage = Locale.ENGLISH))
        assertEquals("Hola, mundo", vm.ui.value!!.selection.text)
        assertEquals(TextActionStep.PickLanguage, vm.ui.value!!.step)
    }

    @Test
    fun `an action shows its loading step, then the result`() {
        vm.start("teh cat", readOnly = false, appLanguage = Locale.ENGLISH)
        vm.run(TextAction.FIX_GRAMMAR)
        assertEquals(TextActionStep.Working(TextAction.FIX_GRAMMAR), vm.ui.value!!.step)
        assertEquals("teh cat", engine.calls.single().text)
        // Only Translate names a language.
        assertNull(engine.calls.single().language)
        engine.next.complete(TextActionOutcome.Done("The cat", "model-x"))
        assertEquals(TextActionStep.Done(TextAction.FIX_GRAMMAR, "The cat"), vm.ui.value!!.step)
    }

    @Test
    fun `translate asks for the chosen language by its English name`() {
        vm.start("Good morning", readOnly = false, appLanguage = Locale.ENGLISH)
        vm.pickLanguage()
        assertEquals(TextActionStep.PickLanguage, vm.ui.value!!.step)
        vm.chooseLanguage(TranslateLanguage("pt-BR"))
        assertEquals(TextActionStep.Choose, vm.ui.value!!.step)
        vm.run(TextAction.TRANSLATE)
        assertEquals("Portuguese (Brazil)", engine.calls.single().language)
    }

    @Test
    fun `no model leads to Settings, with the provider's reason when there is one`() {
        vm.start("text", readOnly = false, appLanguage = Locale.ENGLISH)
        vm.run(TextAction.REWRITE)
        engine.next.complete(TextActionOutcome.NoModel())
        assertEquals(TextActionStep.NoModel(null), vm.ui.value!!.step)

        engine.next = CompletableDeferred()
        vm.run(TextAction.REWRITE)
        engine.next.complete(TextActionOutcome.NoModel(EngineText.Plain("Add an API key for Example.")))
        assertEquals(TextActionStep.NoModel(UiText.Plain("Add an API key for Example.")), vm.ui.value!!.step)
    }

    @Test
    fun `a failure can be retried`() {
        vm.start("text", readOnly = false, appLanguage = Locale.ENGLISH)
        vm.run(TextAction.SHORTER)
        engine.next.complete(TextActionOutcome.Failed("Rate limited"))
        assertEquals(TextActionStep.Failed(TextAction.SHORTER, "Rate limited"), vm.ui.value!!.step)
        engine.next = CompletableDeferred()
        vm.run(TextAction.SHORTER)
        assertEquals(2, engine.calls.size)
        engine.next.complete(TextActionOutcome.Done("Short", "m"))
        assertEquals(TextActionStep.Done(TextAction.SHORTER, "Short"), vm.ui.value!!.step)
    }

    @Test
    fun `cancel drops the request, and its late answer isn't shown`() {
        vm.start("text", readOnly = false, appLanguage = Locale.ENGLISH)
        val pending = engine.next
        vm.run(TextAction.REWRITE)
        vm.cancel()
        assertEquals(TextActionStep.Choose, vm.ui.value!!.step)
        pending.complete(TextActionOutcome.Done("late", "m"))
        assertEquals(TextActionStep.Choose, vm.ui.value!!.step)
    }

    @Test
    fun `a read-only field, or a selection that was cut, can't be replaced`() {
        vm.start("text", readOnly = true, appLanguage = Locale.ENGLISH)
        assertFalse(vm.ui.value!!.editable)
        assertFalse(vm.ui.value!!.canReplace)

        val long = main.own(ProcessTextViewModel(engine))
        long.start("a".repeat(TextActionPrompts.MAX_CHARS + 1), readOnly = false, appLanguage = Locale.ENGLISH)
        assertTrue(long.ui.value!!.selection.cut)
        assertTrue(long.ui.value!!.editable)
        assertFalse(long.ui.value!!.canReplace)
    }
}
