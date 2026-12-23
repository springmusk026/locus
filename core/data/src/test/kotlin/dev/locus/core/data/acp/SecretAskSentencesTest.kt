package dev.locus.core.data.acp

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** Sure words are read in each sentence, and "pass code" in each part of one (#864). */
class SecretAskSentencesTest {

    private fun level(text: String) = SecretAsk.level(text)

    private fun assertNotCertain(texts: List<String>) {
        for (text in texts) assertNotEquals(SecretLevel.CERTAIN, level(text), text)
    }

    private fun assertCertain(texts: List<String>) {
        for (text in texts) assertEquals(SecretLevel.CERTAIN, level(text), text)
    }

    @Test
    fun `the issue's questions are not certain`() {
        assertNotCertain(
            listOf(
                "All tests pass. Code is ready. Merge now?", "Do the tests pass? Code review next?", "Which files should I pass? Code or docs?",
                "Should I pass word_count to the parser?", "Need access? Code is in the repo.",
            ),
        )
    }

    @Test
    fun `pass and a word across a pause are not certain`() {
        assertNotCertain(
            listOf(
                "All tests pass, code is ready.", "Status: pass: code is ready", "Status: pass\ncode is ready", "Lint (pass) code next?",
                "Lint pass – code next?", "Lint pass — code next?", "Lint pass - code next?", "the tests pass. code is ready",
                "Should I pass codeBlock along?", "Do we pass phrase-level hints?", "Lint pass，code next?", "Lint pass：code next?",
                "Lint pass、code next?", "Did it pass?\" Code is ready.", "Did it pass!** Code next?",
            ),
        )
    }

    @Test
    fun `pass as a verb is not certain, but still maybe`() {
        val verbs = listOf(
            "Should I pass code to the parser?", "Can we pass code through?", "They pass code around.", "Do you want me to pass code in?",
            "Should I ask us to pass code along?", "The tests pass code coverage?", "Checks pass code quality?", "Builds pass code review?",
            "Does this pass code review?", "Will it pass code reviews?", "Does it pass code coverage?", "Will it pass code quality?",
        )
        for (text in verbs) assertEquals(SecretLevel.MAYBE, level(text), text)
    }

    @Test
    fun `Spanish, Portuguese and Chinese words across a sentence end are not certain`() {
        assertNotCertain(
            listOf(
                "Revisa el código. ¿Acceso denegado?", "Revise o código. Acesso negado?", "已启用2FA。代码已就绪，合并吗？",
                "¿Revisaste el código? Acceso listo.", "Viu o código? Acesso liberado.", "启用了2FA！代码可以合并了。",
            ),
        )
    }

    @Test
    fun `real asks stay certain in every language, with harmless sentences around them`() {
        assertCertain(
            listOf(
                "Enter your pass code", "Enter the pass code to continue", "What's your pass code?", "Is this pass code right?",
                "pass-code", "pass_code", "pass_code_hash", "Pass Phrase", "access code", "api.key", "2FA: code", "Enter your auth. key",
                "/access?code=", "Your access\ncode?", "What is your recovery… code?", "What is your recovery... code?",
                "All tests pass. Enter your pass code.", "Enter your pass code. All tests pass.", "Tests pass! What's the API key?",
                "Revisa el código. Ingresa tu contraseña.", "Ingresa el código de acceso. Gracias.", "¿Listo? Ingresa tu clave de acceso.",
                "Revise o código. Digite sua senha.", "Digite o código de acesso. Obrigado.", "Pronto? Informe a chave de acesso.",
                "测试通过。请输入验证码。", "请输入密码。测试通过。", "已启用2FA代码", "代码已就绪。请输入访问码？",
            ),
        )
    }

    @Test
    fun `sure words that meet across a sentence end are at least maybe, so voice takes no free text`() {
        val texts = listOf(
            "Is this for recovery? Phrase it differently?", "Plant the seed. Phrase next?", "Reviso la frase. ¿Semilla nueva?",
            "Revise a frase. Semente nova?", "Need access? Code is in the repo.", "已启用2FA。代码已就绪，合并吗？",
        )
        for (text in texts) assertEquals(SecretLevel.MAYBE, level(text), text)
    }

    @Test(timeout = 5_000)
    fun `long inputs are checked in linear time`() {
        for (piece in listOf("pass. ", "...", " ", "pass ", "pass", "? ", ". a", "pass\u3000", "- ")) {
            level(piece.repeat(10_000))
            level("x" + piece.repeat(10_000) + "pass code")
        }
        assertEquals(SecretLevel.CERTAIN, level("a. ".repeat(10_000) + "Enter your pass code"))
    }
}
