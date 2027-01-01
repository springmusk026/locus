package dev.locus.core.integrations

import dev.locus.core.agent.Tool
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** The approval lines of the integrations' tools that ask, as core/agent's ApprovalLinesTest checks its own. */
class IntegrationApprovalLinesTest {
    private val base = Files.createTempDirectory("lines").toFile()
    private val ws = Workspace(File(base, "workspace"), File(base, "trash"))
    private val http = HttpClient(MockEngine { respond("") })

    private val tools: Map<String, Tool> =
        (integrationTools(http, SecretResolver { null }, ws) + emailTools(SecretResolver { null })).associateBy { it.spec.name }

    private fun args(json: String) = Json.parseToJsonElement(json) as JsonObject

    /** [name] with [json] says [english], and its line as data says the same. */
    private fun says(english: String, name: String, json: String) {
        val tool = assertNotNull(tools[name], name)
        val a = args(json)
        assertEquals(english, tool.describe(a), "$name $json")
        val line = assertNotNull(tool.describeText(a), "$name has no line as data")
        assertEquals(english, line.english, "$name $json")
    }

    @Test
    fun emailSaysWhatItAlwaysSaid() {
        says("Send email to a@b.com: “Hi” — Body text", "email_send", """{"to":"Ann <a@b.com>","subject":"Hi","body":"Body\n text"}""")
        says("Send email to a@b.com (cc c@d.com): “reply” — ok", "email_send", """{"to":"a@b.com","cc":"c@d.com","body":"ok","reply_to_message_id":"m1"}""")
        says("Send email to (an invalid address list, which won't be sent): “(no subject)” — ", "email_send", """{"to":"not an address"}""")
        // Locus's own words inside the line are data too, so the card words them in the same language.
        val line = tools.getValue("email_send").describeText(args("""{"to":"not an address"}"""))!!
        assertEquals(ApprovalLineText(ApprovalPhrase.EMAIL_INVALID_ADDRESSES), line.args[0])
        assertEquals(ApprovalLineText(ApprovalPhrase.EMAIL_NO_SUBJECT), line.args[1])
    }

    @Test
    fun platformWritesSayWhatTheyAlwaysSaid() {
        says("Open issue “Crash” in me/app", "github_create_issue", """{"repo":"me/app","title":"Crash"}""")
        says("Comment on me/app#12", "github_comment", """{"repo":"me/app","number":12}""")
        says("Deploy site to Vercel project web (production)", "vercel_deploy", """{"path":"site","project":"web","production":true}""")
        says("Deploy site to Vercel project web (preview)", "vercel_deploy", """{"path":"site","project":"web"}""")
        says("Redeploy dpl_1 to Vercel project web (preview)", "vercel_deploy", """{"redeploy_id":"dpl_1","project":"web"}""")
        says("Set API_URL on Vercel project web", "vercel_env_set", """{"key":"API_URL","project":"web","value":"x"}""")
        says("Deploy site to Netlify site blog (draft)", "netlify_deploy", """{"path":"site","site":"blog"}""")
        says("Deploy site to Netlify site blog (production)", "netlify_deploy", """{"path":"site","site":"blog","production":true}""")
        says("Set KEY on Netlify site blog", "netlify_env_set", """{"key":"KEY","site":"blog"}""")
        says("Deploy Render service api", "render_deploy", """{"service":"api"}""")
        says("Deploy Render service api at abcdef1 (clear cache)", "render_deploy", """{"service":"api","commit":"abcdef1234","clear_cache":true}""")
        says("Set KEY on Render service api", "render_env_set", """{"key":"KEY","service":"api"}""")
        says("Resume Render service api", "render_suspend", """{"service":"api","action":" Resume"}""")
        says("Suspend Render service api", "render_suspend", """{"service":"api","action":"suspend"}""")
        says("Run SQL on proj: delete from t where id = 1", "supabase_sql", """{"project":"proj","sql":"delete from t\n where id = 1"}""")
        says("Deploy fn as Edge Function hello on proj", "supabase_function_deploy", """{"path":"fn","slug":"hello","project":"proj"}""")
        says("Set DNS CNAME www → example.com in example.org", "cloudflare_dns_set", """{"type":"cname","name":"www","content":"example.com","zone":"example.org"}""")
        says("Delete DNS record r1 from example.org", "cloudflare_dns_delete", """{"record_id":"r1","zone":"example.org"}""")
        says("Deploy Pages project blog (production)", "cloudflare_pages_deploy", """{"project":"blog"}""")
        says("Deploy Pages project blog from dev", "cloudflare_pages_deploy", """{"project":"blog","branch":"dev"}""")
        says("Publish site to Cloudflare as blog.workers.dev", "cloudflare_deploy_static", """{"path":"site","name":"blog"}""")
        says("Publish site to Cloudflare as blog.workers.dev (single-page app)", "cloudflare_deploy_static", """{"path":"site","name":"blog","spa":true}""")
    }
}
