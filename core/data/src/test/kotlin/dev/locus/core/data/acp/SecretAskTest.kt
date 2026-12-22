package dev.locus.core.data.acp

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Which words ask for a secret (#829): tables of both sides, at both levels. */
class SecretAskTest {

    private fun level(text: String) = SecretAsk.level(text)

    @Test
    fun `password, token and key words are certain in every language Locus ships in, mixed text too`() {
        val certain = listOf(
            // English.
            "password", "Passphrase", "passcode", "pwd", "Your token", "client_secret", "credentials", "PIN", "OTP", "2FA code",
            "API key", "access key", "private key", "secret key", "verification code",
            "one-time code", "recovery code", "backup codes", "seed phrase", "CVV",
            // Spanish.
            "contraseña", "Contrasena", "clave de acceso", "clave secreta", "clave privada", "clave API", "clave de la API",
            "credencial", "credenciales", "código de verificación", "codigo de acceso", "frase de contraseña",
            // Portuguese.
            "senha", "palavra-passe", "chave de acesso", "chave API", "chave da API", "chave privada", "chave secreta",
            "credencial", "credenciais", "código de verificação", "código de acesso",
            // Chinese.
            "密码", "口令", "令牌", "密钥", "私钥", "秘钥", "凭据", "凭证", "验证码", "访问码", "助记词", "通行码", "授权码", "安全码",
            "请输入PIN", "输入OTP", "请输入2FA代码", "请输入邮箱授权码", "What's the card's CVV?",
            // Mixed, and the shapes of field names.
            "Ingresa tu API key", "请输入 GitHub token", "senha do banco (password)", "dbPassword", "api_key", "claveAcceso",
            "DB-PASSWORD", "chaveDeAcesso", "APIKey", "ｐａｓｓｗｏｒｄ", "con\u200Btraseña", "pass\u00ADword",
        )
        for (text in certain) assertEquals(SecretLevel.CERTAIN, level(text), text)
    }

    @Test
    fun `everything the earlier English pattern matched still matches`() {
        val earlier = Regex("""pass(word|phrase|code)|\bpwd\b|token|secret|(api|access|private)[ _-]?key|credential|\bpin\b|\botp\b""", RegexOption.IGNORE_CASE)
        val samples = listOf(
            "max_tokens", "tokenizer", "Passwords", "mySecretThing", "privatekey", "access-key", "credentialsFile", "pin-code",
            "OTP-VALUE", "user-pwd", "PASSCODE", "x-api-key", "AccessKeyId", "the PIN.", "otp", "secretary",
        )
        for (text in samples) {
            assertTrue(earlier.containsMatchIn(text), "sample $text")
            assertEquals(SecretLevel.CERTAIN, level(text), text)
        }
    }

    @Test
    fun `a bare key or code, other languages' password words and an unfamiliar script are only maybe`() {
        val maybe = listOf(
            "Which key binding?", "La clave", "A chave", "Enter the code", "¿Qué código?", "保密信息", "Mot de passe", "Passwort", "Kennwort",
            "Ваш пароль?", "パスワード", "비밀번호", "Как назвать проект?", "プロジェクトの名前は？",
        )
        for (text in maybe) assertEquals(SecretLevel.MAYBE, level(text), text)
    }

    @Test
    fun `a Latin word written against a Chinese one is still a word`() {
        for (text in listOf("请输入PIN码", "输入OTP验证", "你的API key是什么", "请输入pwd")) assertEquals(SecretLevel.CERTAIN, level(text), text)
        for (text in listOf("你的key是什么？", "OpenAI的key", "请输入code")) assertEquals(SecretLevel.MAYBE, level(text), text)
    }

    @Test
    fun `recovery phrases are secrets in every language`() {
        val texts = listOf(
            "Frase semilla", "Frase de recuperación", "Frase semente", "Frase de recuperação", "恢复短语", "动态码",
        )
        for (text in texts) assertEquals(SecretLevel.CERTAIN, level(text), text)
    }

    @Test
    fun `codes, keys and strings that name a part of a program are only maybe (review 5)`() {
        val maybe = listOf(
            "Should I move the authentication code into middleware?", "Where's the login code?", "Run a security code review?",
            "Which SSH key should I use?", "Which signing key?", "encryption key", "Enable 2FA on the repo?", "MFA", "auth code",
            "Where should the connection string go?", "Cadena de conexión", "String de conexão", "数据库连接字符串", "código de seguridad",
            "código de segurança",
        )
        for (text in maybe) assertEquals(SecretLevel.MAYBE, level(text), text)
    }

    @Test
    fun `ordinary questions ask for nothing secret`() {
        val none = listOf(
            "Which database?", "¿Qué nombre le pongo al proyecto?", "Qual é o nome do projeto?", "项目叫什么名字？", "Keyboard layout",
            "Branch name", "Go to Kentucky?", "Which monkey?", "Spinner style", "Shipping address", "Pick an option", "Other",
            "question_0_custom", "Release notes", "¿Cuál es el puerto?", "Qual é a porta?", "端口号是多少？", "Δ",
        )
        for (text in none) assertEquals(SecretLevel.NONE, level(text), text)
    }

    @Test
    fun `normalising takes case, accents, widths, invisible characters and name shapes out`() {
        assertEquals("db password", SecretAsk.normalize("dbPassword"))
        assertEquals("clave acceso", SecretAsk.normalize("claveAcceso"))
        assertEquals("api key", SecretAsk.normalize("API_Key"))
        assertEquals("api key", SecretAsk.normalize("APIKey"))
        assertEquals("contrasena", SecretAsk.normalize("Contraseña"))
        assertEquals("password", SecretAsk.normalize("ｐａｓｓｗｏｒｄ"))
        assertEquals("password", SecretAsk.normalize("pass\u200Bword"))
        assertEquals("数据库密码是什么", SecretAsk.normalize("数据库密码是什么？"))
        assertEquals("パスワード", SecretAsk.normalize("パスワード"))
    }

    @Test(timeout = 5_000)
    fun `a long text is checked in linear time`() {
        val long = "clave ".repeat(20_000) + "a".repeat(100_000) + "-_".repeat(50_000)
        assertEquals(SecretLevel.MAYBE, level(long))
    }
}
