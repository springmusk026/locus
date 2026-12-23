package dev.locus.core.data.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The text rules of a backup without keys (#847): JSON stays JSON of the same shape, and nothing else moves. */
class BackupTextTest {
    private val sk = "sk-" + "madeUpKey0123456789abcdef"
    private val t = BackupText(listOf("Vault" + "Only-77xq-Plover"))

    @Test
    fun `text without anything to take out is the same instance, and text with a key loses it`() {
        val plain = "Nothing here but the weather."
        assertSame(plain, t.text(plain))
        assertEquals("use [secret] now", t.text("use $sk now"))
        assertEquals("[secret] in the vault", t.text("VaultOnly-77xq-Plover in the vault"))
    }

    @Test
    fun `JSON is cleaned as JSON, escapes survive and a string stays a string`() {
        val raw = """{"note":"say \"hi\" \\ then $sk","n":1.50,"list":["$sk",true,null],"nested":"{\"inner\":\"$sk\"}"}"""
        val out = t.text(raw)
        val o = Json.parseToJsonElement(out) as JsonObject
        assertEquals("say \"hi\" \\ then [secret]", (o["note"] as JsonPrimitive).content)
        assertEquals("1.50", o["n"].toString())
        assertEquals("""["[secret]",true,null]""", o["list"].toString())
        val nested = (o["nested"] as JsonPrimitive)
        assertTrue(nested.isString)
        assertEquals("""{"inner":"[secret]"}""", nested.content)
        assertFalse(sk in out)
    }

    @Test
    fun `a credential's name counts beside its value, and in Locus's own JSON type, ids and paths never change`() {
        val out = Json.parseToJsonElement(t.own("""{"client_secret":"abcdef123456","type":"$sk","path":"/x/$sk","id":"$sk"}""")) as JsonObject
        assertEquals("[secret]", (out["client_secret"] as JsonPrimitive).content)
        listOf("type", "path", "id").forEach { assertTrue(sk in (out[it] as JsonPrimitive).content, it) }
    }

    @Test
    fun `in a tool's result, its arguments and JSON inside a string, ids, paths and types lose a key too`() {
        val vault = "Vault" + "Only-77xq-Plover"
        listOf(
            t.text("""{"id":"$sk","path":"/x/$vault","type":"$sk"}"""),
            t.arguments("""{"id":"$vault","file":"$sk"}"""),
            t.own("""{"note":"{\"id\":\"$sk\"}"}"""),
        ).forEach { out ->
            assertFalse(sk in out || vault in out, out)
            Json.parseToJsonElement(out)
        }
    }

    @Test
    fun `a number under a credential's name or equal to a vault value becomes the label, counts and booleans stay`() {
        val digits = BackupText(listOf("31415926"))
        val args = Json.parseToJsonElement(digits.arguments("""{"password":12345678,"pin":1234,"max_tokens":4096,"n":31415926,"ok":true,"x":null}""")) as JsonObject
        assertEquals(JsonPrimitive("[redacted: password]"), args["password"])
        assertEquals(JsonPrimitive("[redacted: password]"), args["pin"])
        assertEquals("4096", args["max_tokens"].toString())
        assertTrue((args["n"] as JsonPrimitive).isString)
        assertFalse("31415926" in args.toString())
        assertEquals("true", args["ok"].toString())
        assertEquals("null", args["x"].toString())
        val free = digits.text("""{"result":31415926,"count":3}""")
        assertFalse("31415926" in free, free)
        assertTrue("\"count\":3" in free, free)
        assertTrue(RawPayloads.holds("""[{"type":"text","text":"ok","n":31415926}]""", digits))
        assertTrue(RawPayloads.holds("""[{"type":"tool_use","id":"t","name":"x","input":{"password":12345678}}]""", digits))
    }

    @Test
    fun `a key that holds a vault value or a token is cleaned outside Locus's own JSON, and keys stay unique`() {
        val vault = "Vault" + "Only-77xq-Plover"
        val out = Json.parseToJsonElement(t.text("""{"$sk":1,"$vault":2,"[secret]":3,"plain":4}""")) as JsonObject
        assertEquals(4, out.size)
        assertFalse(out.keys.any { sk in it || vault in it }, out.keys.toString())
        val args = t.arguments("""{"headers":{"$sk":"v"}}""")
        assertFalse(sk in args, args)
        assertTrue(RawPayloads.holds("""[{"type":"text","text":"ok","$sk":"x"}]""", t))
        // Locus's own keys stay as written.
        assertTrue(sk in t.own("""{"$sk":"plain words"}"""))
    }

    @Test
    fun `arguments keep their labels and their shape`() {
        val args = """{"headers":{"Authorization":"Bearer abcdefgh12345678"},"password":"hunter22","max_tokens":4096,"q":"plain"}"""
        val out = Json.parseToJsonElement(t.arguments(args)) as JsonObject
        assertEquals("[redacted: Authorization header]", ((out["headers"] as JsonObject)["Authorization"] as JsonPrimitive).content)
        assertEquals("[redacted: password]", (out["password"] as JsonPrimitive).content)
        assertEquals("4096", out["max_tokens"].toString())
        assertEquals("plain", (out["q"] as JsonPrimitive).content)
        val untouched = """{ "q" : "plain words" }"""
        assertSame(untouched, t.arguments(untouched))
    }

    @Test
    fun `JSON is followed a bounded number of levels down`() {
        var nested = "\"$sk\""
        repeat(BackupJson.MAX_DEPTH + 2) { nested = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive("{\"v\":$nested}")) }
        val out = t.text(Json.parseToJsonElement(nested).let { (it as JsonPrimitive).content })
        assertFalse(sk in out)
        Json.parseToJsonElement(out)
    }

    @Test
    fun `a duplicate member never goes in unread`() {
        val raw = """{"a":"$sk","a":"fine"}"""
        val out = t.text(raw)
        assertFalse(sk in out, out)
    }

    @Test
    fun `a diff keeps every line and its mark`() {
        val pem = "-----BEGIN " + "RSA PRIVATE KEY-----"
        val diff = "@@ -1,2 +1,5 @@\n context\n-old $sk\n+$pem\n+MIIEowIBAAKCAQEA0\n+-----END " + "RSA PRIVATE KEY-----\n+after"
        val out = DiffText.clean(diff, t)
        assertEquals(listOf("@@ -1,2 +1,5 @@", " context", "-old [secret]", "+[secret]", "+[secret]", "+[secret]", "+after"), out.lines())
        val plain = "@@ -1 +1 @@\n-a\n+b"
        assertSame(plain, DiffText.clean(plain, t))
    }

    @Test
    fun `a raw payload that held a key goes, one left with nothing but thinking is null`() {
        assertTrue(RawPayloads.holds("""[{"type":"text","text":"$sk"}]""", t))
        assertFalse(RawPayloads.holds("""[{"type":"thinking","thinking":"ok","signature":"sk-abcdefghijklmnopqrstu"}]""", t))
        assertTrue(RawPayloads.holds("""[{"type":"tool_use","id":"t","name":"x","input":{"password":"hunter22"}}]""", t))
        assertFalse(RawPayloads.holds("""[{"type":"text","text":"password is a word"}]""", t))
        assertNull(RawPayloads.withoutThinking("""[{"type":"thinking","thinking":"a","signature":"s"},{"type":"redacted_thinking","data":"d"}]"""))
        assertEquals("""[{"type":"text","text":"x"}]""", RawPayloads.withoutThinking("""[{"type":"thinking","thinking":"a","signature":"s"},{"type":"text","text":"x"}]"""))
        val none = """[{"type":"text","text":"x"}]"""
        assertSame(none, RawPayloads.withoutThinking(none))
    }

    @Test
    fun `what a connector's cleaning removed is found between what stayed`() {
        assertEquals(listOf("hunter2xyzw"), ConnectorProposals.removed("npx srv --api-key hunter2xyzw --port 1", "npx srv --api-key REMOVED --port 1"))
        assertEquals(listOf("correct horse battery"), ConnectorProposals.removed("srv --password \"correct horse battery\"", "srv --password REMOVED"))
        assertEquals(emptyList(), ConnectorProposals.removed("srv -p abc", "srv -p REMOVED"))
        assertEquals(emptyList(), ConnectorProposals.removed("same", "same"))
    }

    @Test
    fun `a connector in a call's arguments is cleaned as a connector file and stays a connector`() {
        val connector = """{"id":"x","kind":"mcp","name":"X","description":"d","baseUrl":"https://me:hunter22pw@mcp.example/mcp"}"""
        val args = JsonObject(mapOf("connector_json" to JsonPrimitive(connector))).toString()
        val text = BackupText(emptyList())
        val out = Json.parseToJsonElement(text.arguments(args)) as JsonObject
        val cleaned = Json.parseToJsonElement((out["connector_json"] as JsonPrimitive).content) as JsonObject
        assertEquals("https://mcp.example/mcp", (cleaned["baseUrl"] as JsonPrimitive).content)
        assertEquals(setOf("hunter22pw"), text.removed)
        assertEquals("x", (cleaned["id"] as JsonPrimitive).content)
        assertFalse("hunter22pw" in out.toString())
    }
}
