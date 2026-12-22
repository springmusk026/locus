package dev.locus.core.data.acp

import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What an agent's question can't make Locus do: hang on its regex, open any app, reuse an answer, hide a password ask. */
class ElicitationSafetyTest {
    @Test(timeout = 5_000)
    fun `a catastrophic pattern can't hang the check, it's only advisory then`() {
        // Polynomial backtracking (n^12): over a minute on a desktop JVM unbounded. (The JVM's own loop memoising
        // makes the textbook `(a+)+$` quick, so it doesn't show the problem.)
        val field = AcpElicitField.Text("t", pattern = "^(.*a){12}$")
        val evil = "a".repeat(40) + "!"
        val started = System.nanoTime()
        // Too slow to decide: not held against the answer (the agent checks it again).
        assertNull(field.problem(AcpElicitValue.Text(evil)))
        assertTrue(System.nanoTime() - started < 1_000_000_000L, "took ${(System.nanoTime() - started) / 1_000_000} ms")
        // A pattern still applies when it can be decided quickly.
        assertEquals(AcpElicitProblem.PATTERN, field.problem(AcpElicitValue.Text("b")))
        // A huge pattern or a huge answer isn't run at all.
        assertNull(AcpElicitField.Text("t", pattern = "^x$" + "|y".repeat(5_000)).problem(AcpElicitValue.Text("z")))
        assertNull(AcpElicitField.Text("t", pattern = "^x$").problem(AcpElicitValue.Text("z".repeat(20_000))))
    }

    @Test
    fun `only a web address can be opened, never another app's scheme or Locus's own`() {
        fun link(url: String) = AcpElicitation(AcpElicitation.Mode.URL, "Sign in", sessionId = "s1", url = url, elicitationId = "e1")
        assertTrue(link("https://github.com/login/device").openable)
        assertTrue(link("http://localhost:8080/callback").openable)
        assertFalse(link("intent://scan/#Intent;scheme=zxing;end").openable)
        assertFalse(link("file:///sdcard/secret.txt").openable)
        assertFalse(link("content://dev.locus.files/x").openable)
        assertFalse(link("locus-debug://signed-in?code=1").openable)
        assertFalse(link("javascript:alert(1)").openable)
        assertFalse(link("https:///nohost").openable)
    }

    @Test
    fun `a question's id is never reused by a later session's question`() = runTest {
        val ids = mutableSetOf<Long>()
        val first = ExternalQuestionDesk { qs -> qs.forEach { ids += it.id } }
        val second = ExternalQuestionDesk { qs -> qs.forEach { ids += it.id } }
        val one = async { first.ask(AcpElicitation(AcpElicitation.Mode.FORM, "a", sessionId = "s1")) }
        val two = async { second.ask(AcpElicitation(AcpElicitation.Mode.FORM, "b", sessionId = "s2")) }
        testScheduler.runCurrent()
        first.cancelAll()
        second.cancelAll()
        one.await()
        two.await()
        // Two sessions (a restart makes a new one): two ids, where per-session counters both said 1.
        assertEquals(2, ids.size)
        // A new process starts above what the last one handed out: ids follow the clock.
        assertTrue(ExternalRequestIds { 1_000L }.next() < ExternalRequestIds { 2_000L }.next())
    }

    @Test
    fun `a field asking for a password, token or key is flagged as secret`() {
        assertTrue(AcpElicitField.Text("password").secret)
        assertTrue(AcpElicitField.Text("x", title = "GitHub token").secret)
        assertTrue(AcpElicitField.Text("x", description = "Your OpenAI API key").secret)
        assertTrue(AcpElicitField.Text("api_key").secret)
        assertTrue(AcpElicitField.Text("client_secret").secret)
        assertTrue(AcpElicitField.Text("passphrase").secret)
        assertFalse(AcpElicitField.Text("branch", title = "Branch name").secret)
        assertFalse(AcpElicitField.Text("question_0_custom", title = "Other").secret)
        assertFalse(AcpElicitField.Text("x", title = "Keyboard layout").secret)
    }

    @Test
    fun `a request whose message, title or description asks for a secret is flagged, whatever its fields are called`() {
        fun form(message: String, title: String? = null, description: String? = null) = AcpElicitation(
            AcpElicitation.Mode.FORM, message, sessionId = "s1", title = title, description = description,
            fields = listOf(AcpElicitField.Text("value", title = "Value")),
        )
        assertTrue(form("Paste your GitHub token").secret)
        assertTrue(form("Sign in", title = "Database password").secret)
        assertTrue(form("One more thing", description = "The API key for the staging server").secret)
        assertFalse(form("Which branch should I use?").secret)
        assertFalse(form("Name the release", title = "Release", description = "Shown in the changelog").secret)
    }

    @Test
    fun `a question asking for a secret in Spanish, Portuguese or Chinese is flagged too, whatever the app's language (#829)`() {
        fun form(message: String) = AcpElicitation(AcpElicitation.Mode.FORM, message, sessionId = "s1", fields = listOf(AcpElicitField.Text("value", title = "Value")))
        for (message in listOf(
            "¿Cuál es la contraseña de la base de datos?", "Qual é a senha do banco?", "数据库密码是什么？",
            "Ingresa tu API key", "请输入 GitHub token", "senha do banco (password)", "Escribe la contrasena", "Introduce la clave de acceso",
            "Pega tu clave API", "Informe a palavra-passe", "Cole a chave de acesso", "请输入私钥", "输入验证码", "Código de verificación",
            "Seed phrase, please", "Recovery code", "One-time code", "ｐａｓｓｗｏｒｄ", "pass\u200Bword",
        )) {
            assertTrue(form(message).secret, message)
        }
        for (field in listOf(
            AcpElicitField.Text("dbPassword"), AcpElicitField.Text("claveAcceso"), AcpElicitField.Text("x", title = "Contraseña"),
            AcpElicitField.Text("senha"), AcpElicitField.Text("x", title = "密钥"), AcpElicitField.Text("chave_api"), AcpElicitField.Text("x", description = "凭证"),
        )) {
            assertTrue(field.secret, field.toString())
        }
        for (message in listOf("Which database?", "¿Qué nombre le pongo al proyecto?", "Qual é o nome do projeto?", "项目叫什么名字？", "Which key binding?", "Go to Kentucky?")) {
            assertFalse(form(message).secret, message)
        }
        assertFalse(AcpElicitField.Text("x", title = "Which key binding?").secret)
    }

    @Test
    fun `a request that asks for a secret masks its only text field, whatever it's called (#829)`() {
        val value = AcpElicitField.Text("value", title = "Value")
        val asks = AcpElicitation(AcpElicitation.Mode.FORM, "¿Cuál es la contraseña de la base de datos?", sessionId = "s1", fields = listOf(value))
        assertTrue(asks.masks(value))
        assertFalse(asks.copy(message = "Which database?").masks(value))
        val other = AcpElicitField.Text("note", title = "Note")
        assertFalse(asks.copy(fields = listOf(value, other)).masks(value), "two text fields: which one is the secret isn't known")
        assertTrue(asks.copy(message = "Hi", fields = listOf(AcpElicitField.Text("password"), other)).masks(AcpElicitField.Text("password")))
    }
}
