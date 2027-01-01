package dev.locus.core.integrations

import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolRegistry
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.tools.Workspace
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The deploy tools' and Publish's secret guard (#462): nothing is uploaded from the workspace root, secret files or files holding keys. */
class SiteSafetyTest {
    private val base = Files.createTempDirectory("sitesafety").toFile()
    private val ws = Workspace(File(base, "workspace"), File(base, "trash"))

    private fun site(vararg files: Pair<String, String>): String {
        files.forEach { (path, text) -> File(ws.root, "site/$path").apply { parentFile.mkdirs() }.writeText(text) }
        return "site"
    }

    private fun refused(path: String = "site", vault: Collection<String> = emptyList()) =
        assertFailsWith<ToolException> { collectSiteFiles(ws, path, vault = vault) }.message!!

    // Built from parts so the repository holds no key-shaped string a secret scanner would flag.
    private val githubToken = "ghp" + "_" + "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8"
    private val openAiKey = "sk-" + "proj-" + "Zx81Kq0LmP7aRt2sWv9yBn4cD6eF"

    @Test
    fun `the workspace itself is refused, however it is named`() {
        site("index.html" to "<h1>hi</h1>")
        for (path in listOf(".", "", "/workspace", "/workspace/", "site/..")) {
            assertTrue("whole workspace" in refused(path), path)
        }
    }

    @Test
    fun `every kind of secret file name is refused and named`() {
        val names = listOf(
            ".env", ".env.local", ".env.production", ".npmrc", ".netrc", "_netrc", ".pypirc", ".git-credentials",
            "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519", "id_rsa.pub", "id_ed25519.pub", "credentials.json", "CREDENTIALS.JSON",
            "server.pem", "tls.key", "cert.p12", "cert.pfx", "release.jks", "debug.keystore", "passwords.kdbx",
        )
        for (name in names) {
            File(ws.root, "site").deleteRecursively()
            site("index.html" to "<h1>hi</h1>", "assets/$name" to "harmless")
            val message = refused()
            assertTrue("site/assets/$name" in message && "nothing was uploaded" in message, "$name: $message")
        }
    }

    @Test
    fun `a token inside a text file is refused without echoing it`() {
        site("index.html" to "<h1>hi</h1>", "js/app.js" to "const a = 1;\nconst key = \"$githubToken\";\n")
        val message = refused()
        assertTrue("site/js/app.js" in message && "line 2" in message, message)
        assertFalse(githubToken in message)

        File(ws.root, "site/js/app.js").writeText("fetch(u, {headers: {Authorization: 'Bearer $openAiKey'}})")
        assertTrue("site/js/app.js" in refused())
    }

    @Test
    fun `a live Stripe key is found, as the scrubber finds it`() {
        assertNotNull(SiteSafety.tokenAt("const stripe = Stripe('${"sk_" + "live_" + "51HfakeFAKEfake0123456789abcdEFGH"}');"))
    }

    @Test
    fun `a private key block and a Supabase service-role key are refused`() {
        site("a.txt" to "-----BEGIN OPENSSH " + "PRIVATE KEY-----\nb3BlbnNzaC1rZXktdjEAAAAA\n-----END OPENSSH " + "PRIVATE KEY-----\n")
        assertTrue("site/a.txt" in refused())
        File(ws.root, "site/a.txt").writeText("const k = '${jwt("""{"iss":"supabase","role":"service_role"}""")}';")
        assertTrue("site/a.txt" in refused())
    }

    @Test
    fun `a vault value is refused, also HTML-escaped or URL-encoded, and never echoed`() {
        val vault = listOf("p&ss<word>123")
        for (text in listOf("x p&ss<word>123 y", "<p>p&amp;ss&lt;word&gt;123</p>", "<a href=\"?q=p%26ss%3Cword%3E123\">")) {
            site("index.html" to text)
            val message = refused(vault = vault)
            assertTrue("site/index.html" in message && "saved in Locus" in message, message)
            assertFalse("p&ss<word>123" in message)
        }
    }

    @Test
    fun `a clean site passes, minified bundles, anon keys and binaries included`() {
        // A minified bundle: SpinKit-style class names (`sk-…`), kebab-case `pk-…`, numeric module ids with long
        // values, a Firebase browser key and a Supabase anon JWT, all of which a normal site ships.
        val bundle = "!function(e){var t={12345678:webpack_require_module_cache_lookup};" +
            "e.innerHTML='<div class=\"sk-three-bounce-delay sk-fading-circle-container\"><i class=\"pk-product-card-image-wrapper\"></i></div>';" +
            "var cfg={apiKey:\"AIza" + "SyD-Abc123Def456Ghi789Jkl012Mno345\",supabaseKey:\"${jwt("""{"iss":"supabase","role":"anon"}""")}\"}}(window);"
        site(
            "index.html" to "<!doctype html><title>x</title><script src=js/app.min.js></script>",
            "js/app.min.js" to bundle,
            "css/site.css" to ".sk-folding-cube-angle-rotate{transform:rotate(90deg)}",
        )
        File(ws.root, "site/logo.png").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0, 0) + githubToken.toByteArray())
        // Bigger than the 2 MB cap: not read.
        File(ws.root, "site/big.txt").writeText("x".repeat(2 * 1024 * 1024 + 1) + githubToken)

        val folder = collectSiteFiles(ws, "site", vault = listOf("vault-secret-123456"))
        assertEquals(listOf("big.txt", "css/site.css", "index.html", "js/app.min.js", "logo.png"), folder.files.map { it.path })
    }

    @Test
    fun `netlify_deploy checks the vault and sends nothing when a file holds a vault value`() = runBlocking<Unit> {
        val seen = mutableListOf<HttpRequestData>()
        val tools = ToolRegistry(
            integrationTools(
                HttpClient(MockEngine { seen += it; respond("{}") }),
                SecretResolver { if (it == "integration-netlify") "nf-token" else null },
                ws,
                VaultValues { listOf("my-vault-token-42") },
            ),
        )
        site("index.html" to "<script>const t='my-vault-token-42'</script>")
        val e = assertFailsWith<ToolException> {
            tools["netlify_deploy"]!!.execute(JsonObject(mapOf("site" to JsonPrimitive("demo"), "path" to JsonPrimitive("site"))))
        }
        assertTrue("site/index.html" in e.message!!, e.message)
        assertTrue(seen.isEmpty(), "nothing may be sent")

        val root = assertFailsWith<ToolException> {
            tools["cloudflare_deploy_static"]!!.execute(JsonObject(mapOf("name" to JsonPrimitive("blog"), "path" to JsonPrimitive("."))))
        }
        assertTrue("whole workspace" in root.message!!)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun `Publish refuses a vault value in the built page before sending`() = runBlocking<Unit> {
        val seen = mutableListOf<HttpRequestData>()
        val publisher = SitePublisher(HttpClient(MockEngine { seen += it; respond("{}") }), SecretResolver { "nf-token" })
        val folder = File(base, "publish/site").apply { mkdirs() }
        File(folder, "index.html").writeText("<p>my-vault-token-42</p>")
        val e = assertFailsWith<ToolException> { publisher.publish(PublishHost.NETLIFY, folder, "locus-x-abc234", update = false, vault = listOf("my-vault-token-42")) }
        assertTrue("index.html" in e.message!!)
        assertTrue(seen.isEmpty())
    }

    private fun jwt(payload: String): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        return enc.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray()) + "." + enc.encodeToString(payload.toByteArray()) + "." + "c2lnbmF0dXJlLXZhbHVlLXg"
    }
}
