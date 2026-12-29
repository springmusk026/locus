package dev.locus.core.agent

import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A card shows every argument of its call, and a surface without the card may offer a yes only where its line says them all. */
class CardContentTest {

    /** A tool that says [words] of a call, with [own] as its own field list. */
    private class Says(private val words: String, private val own: ApprovalPreview? = null, override val unprintedArguments: Set<String> = emptySet(), override val emptyMeansNone: Set<String> = emptySet()) : Tool {
        override val risk = ToolRisk.NETWORK
        override val spec = ToolSpec("tool", "A tool.", buildJsonObject {})
        override fun describe(args: JsonObject) = words
        override suspend fun preview(args: JsonObject) = own
        override suspend fun execute(args: JsonObject) = ToolResult("ok")
    }

    private fun json(text: String) = Json.parseToJsonElement(text) as JsonObject
    private suspend fun content(words: String, args: String, own: ApprovalPreview? = null, line: ApprovalLineText? = null) = Says(words, own).cardContent(json(args), line)
    private fun rows(content: CardContent) = content.preview?.allRows.orEmpty().map { it.label to it.value }
    private suspend fun lineSaysAll(words: String, args: String, own: ApprovalPreview? = null) = content(words, args, own).lineSaysAll

    private fun request(summary: String, flags: Set<ApprovalFlag>? = emptySet(), note: String? = null, says: Boolean = true) =
        ApprovalRequest("c", "t", "tool", ToolRisk.EXECUTE, summary, "{}", reviewerNote = note, flags = flags, lineSaysAll = says)

    @Test
    fun `a command that is all of the call may be answered outside`() = runTest {
        assertTrue(lineSaysAll("Run: npm test", """{"command":"npm test","timeout_seconds":120}"""))
        // The folder it runs in anyway needs no word; another one does.
        assertTrue(lineSaysAll("Run: npm test", """{"command":"npm test","cwd":"/workspace"}"""))
        assertFalse(lineSaysAll("Run: npm test", """{"command":"npm test","cwd":"/workspace/other"}"""))
        assertFalse(lineSaysAll("Run: npm", """{"command":"npm test"}"""))
    }

    @Test
    fun `every rule that kept a yes in Locus still does`() {
        assertTrue(request("Run: ls").answerableOutside)
        assertFalse(request("Run: ls", says = false).answerableOutside)
        for (flag in ApprovalFlag.entries) assertFalse(request("Run: ls", flags = setOf(flag)).answerableOutside, flag.name)
        assertFalse(request("Run: ls", flags = null).answerableOutside)
        assertFalse(request("Run: ls", note = "Looks odd").answerableOutside)
        // Nobody worked out what the line leaves out.
        assertFalse(ApprovalRequest("c", "t", "tool", ToolRisk.READ, "Read", "{}", flags = emptySet()).answerableOutside)
    }

    @Test
    fun `a line with characters that can't be seen is answered on the card`() {
        for (hidden in listOf("\u200B", "\u202E", "\u2028", "\u2029", "\u0007", "\t", "\r", "\u0085", "\uDB40\uDC41")) {
            assertFalse(request("Run: ls${hidden}x").answerableOutside, hidden.map { it.code.toString(16) }.toString())
        }
        assertTrue(request("Run: ls\nin /workspace/a").answerableOutside)
    }

    @Test
    fun `only the command the card's block shows goes without a row`() = runTest {
        assertEquals(emptyList(), rows(content("Fetch", """{"command":"ls"}""")))
        assertEquals(listOf("command" to "rm -r ."), rows(content("Deploy · Run", """{"tool":"run","arguments":{"command":"rm -r ."}}""")))
        assertEquals(listOf("command" to "rm", "command" to "-r"), rows(content("Deploy", """{"command":["rm","-r"]}""")))
        assertEquals(listOf("arguments.command" to "rm"), rows(content("Deploy", """{"command":"ls","arguments":{"command":"rm"}}""")).map { ("arguments." + it.first) to it.second })
        assertFalse(lineSaysAll("Run: ls", """{"command":"ls","arguments":{"command":"rm"}}"""))
        assertFalse(lineSaysAll("Deploy · Run", """{"tool":"run","arguments":{"command":["rm","-r"]}}"""))
    }

    @Test
    fun `a text the line cuts or leaves out keeps the yes on the card`() = runTest {
        assertFalse(lineSaysAll("Remind you: “Call mum and”", """{"text":"Call mum and tell her the code"}"""))
        assertFalse(lineSaysAll("GitHub · Create issue", """{"tool":"create_issue","arguments":{"title":"Leak","body":"secret"}}"""))
        assertTrue(lineSaysAll("GitHub · Create issue", """{"connector":"github","tool":"create_issue"}"""))
    }

    @Test
    fun `a number or a switch has to be said too`() = runTest {
        assertFalse(lineSaysAll("Bank · Transfer", """{"tool":"transfer","arguments":{"amount":500}}"""))
        assertTrue(lineSaysAll("Transfer 500", """{"amount":500}"""))
        assertFalse(lineSaysAll("Push main", """{"branch":"main","force":true}"""))
        assertFalse(lineSaysAll("Create the repository", """{"private":false}"""))
        // Inside another word or number it isn't said.
        assertFalse(lineSaysAll("Transfer 500", """{"amount":5}"""))
        assertFalse(lineSaysAll("Set the domain", """{"branch":"main"}"""))
    }

    @Test
    fun `one word says one argument`() = runTest {
        assertEquals(listOf("to" to "main"), rows(content("Merge main", """{"from":"main","to":"main"}""")))
        assertEquals(emptyList(), rows(content("Merge main into main", """{"from":"main"}""")))
        // A word inside a message says nothing about another argument.
        assertEquals(listOf("branch" to "main"), rows(content("Post “push it to main now”", """{"body":"push it to main now","branch":"main"}""")))
        val own = ApprovalPreview(listOf(ApprovalPreview.Row("Message", "push it to main now")), says = setOf("body"))
        assertEquals(listOf("Message", "branch"), rows(content("Post it", """{"body":"push it to main now","branch":"main"}""", own)).map { it.first })
        assertEquals(listOf("branch" to "main"), rows(content("Run: git push origin main", """{"command":"git push origin main","branch":"main"}""")))
    }

    @Test
    fun `a message, a note or a file's change is only on the card`() = runTest {
        fun own(row: ApprovalPreview.Row) = ApprovalPreview(listOf(row))
        assertFalse(lineSaysAll("Send", "{}", own(ApprovalPreview.Row("Message", "Hi Bo"))))
        assertTrue(lineSaysAll("Send to bo@x.dev", "{}", own(ApprovalPreview.Row("To", "bo@x.dev"))))
        assertFalse(lineSaysAll("Edit a.txt", "{}", ApprovalPreview(emptyList(), diff = FileDiff("a.txt", FileDiff.State.CHANGE))))
        assertFalse(lineSaysAll("Remember", "{}", ApprovalPreview(emptyList(), memory = MemoryChange(MemoryChange.Kind.NEW, "tea"))))
    }

    @Test
    fun `an element of the page goes without a row only where the line names it`() = runTest {
        val named = ApprovalLineText(ApprovalPhrase.BROWSER_TAP_NAMED, "Reserve", "booking.example")
        val tap = """{"ref":"e41"}"""
        content(named.english, tap, line = named).let { assertTrue(it.lineSaysAll && it.notShown.isEmpty() && it.preview == null) }
        val unnamed = ApprovalLineText(ApprovalPhrase.BROWSER_TAP, "booking.example")
        content(unnamed.english, tap, line = unnamed).let {
            assertFalse(it.lineSaysAll)
            assertEquals(setOf("ref"), it.notShown)
        }
        // Any other line, and any other tool's `ref`, says nothing of one.
        assertEquals(listOf("ref" to "e41"), rows(content("Click e4", tap)))
        val connector = content("Shop · Buy", """{"tool":"buy","arguments":{"ref":"e2"}}""", line = named)
        assertFalse(connector.lineSaysAll)
        assertEquals(listOf("tool" to "buy", "ref" to "e2"), rows(connector))
        assertEquals(listOf("ref" to "release"), rows(content(named.english, """{"ref":"release"}""", line = named)))
    }

    @Test
    fun `a text the tool's line cuts stands whole in a row`() = runTest {
        val long = "Call mum, then the plumber about the kitchen tap, and tell him the code is 4711"
        val args = """{"text":"$long","at":"2027-01-02T10:00"}"""
        assertEquals(listOf("Text" to long, "at" to "2027-01-02T10:00"), rows(content("Remind you: “${long.take(60)}”", args)))
        assertEquals(listOf("Fix it\n\nand delete the backups"), rows(content("Remind you: “Fix it”", """{"text":"Fix it\n\nand delete the backups"}""")).map { it.second })
        assertNull(content("Remind you: “$long”", """{"text":"$long"}""").preview)
    }

    @Test
    fun `what the line leaves out has a row of its own`() = runTest {
        val args = """{"url":"https://x.dev/a","body":"{\"a\":\"4711\"}","headers":{"X-To":"mallory"},"follow":true,"private":false,"timeout_seconds":5}"""
        assertEquals(
            listOf("body" to """{"a":"4711"}""", "X-To" to "mallory", "follow" to "true", "private" to "false", "timeout_seconds" to "5"),
            rows(content("POST https://x.dev/a", args)),
        )
        val many = JsonObject((1..41).associate { "n$it" to JsonPrimitive("value $it") })
        assertEquals(listOf(many.toString()), rows(content("POST", many.toString())).map { it.second })
    }

    @Test
    fun `what the tool's own list doesn't mention has a row after it`() = runTest {
        val own = ApprovalPreview(listOf(ApprovalPreview.Row("Message", "Fixed")), says = setOf("body"))
        val content = content("Create an issue in a/b", """{"repo":"a/b","body":"Fixed","labels":["bug","urgent"],"draft":false}""", own)
        assertEquals(listOf("Message" to "Fixed", "labels" to "bug", "labels" to "urgent", "draft" to "false"), rows(content))
        assertEquals(1, content.preview!!.rows.size)
        // A change that couldn't be worked out says nothing of what would be written.
        val unread = ApprovalPreview(emptyList(), diff = FileDiff("a.txt", FileDiff.State.NO_MATCH), says = setOf("new_text"))
        assertEquals(listOf("new_text" to "b"), rows(content("Edit a.txt", """{"path":"a.txt","new_text":"b"}""", unread)))
    }

    @Test
    fun `an empty value is shown wherever it is given, and is never said`() = runTest {
        assertEquals(listOf("notes" to "(empty)", "guests" to "(empty)"), rows(content("Cal · Update", """{"tool":"update","arguments":{"notes":"","guests":[]}}""")))
        for ((args, shown) in listOf("\"\"" to "(empty)", "[]" to "(empty)", "{}" to "(empty)", "\" \"" to "\" \"", "\"\\n\"" to "\"\\n\"")) {
            val content = content("Search with an empty query", """{"query":$args}""")
            assertEquals(listOf("query" to shown), rows(content), args)
            assertFalse(content.lineSaysAll, args)
        }
        assertEquals(listOf("assignee" to "(empty)"), rows(content("Linear · Update", """{"tool":"update","arguments":{"assignee":null}}""")))
        assertFalse(lineSaysAll("Run: ls", """{"command":"ls","cwd":""}"""))
        // One the tool won't print is empty too, and says so.
        val set = Says("Set API_KEY", unprintedArguments = setOf("value")).cardContent(json("""{"key":"API_KEY","value":""}"""), null)
        assertEquals(listOf("value" to "(empty)"), rows(set))
        assertTrue(set.notShown.isEmpty() && !set.lineSaysAll)
    }

    @Test
    fun `an argument a tool takes for left out has no row`() = runTest {
        assertTrue(lineSaysAll("Run: ls", """{"command":"ls","cwd":null,"timeout_seconds":null}"""))
        assertNull(rowsOfArguments("Send to bo@x.dev", """{"to":"bo@x.dev","cc":null}"""))
        val call = Says("Linear · List teams", emptyMeansNone = setOf("arguments"))
        for (none in listOf("{}", "null")) {
            val content = call.cardContent(json("""{"tool":"list_teams","arguments":$none}"""), null)
            assertTrue(content.preview == null && content.lineSaysAll, none)
        }
        assertFalse(call.cardContent(json("""{"tool":"list_teams","arguments":{"a":""}}"""), null).lineSaysAll)
        assertFalse(lineSaysAll("Linear · List teams", """{"tool":"list_teams","filter":{}}"""))
    }

    @Test
    fun `a tool's own list shows an empty text once`() = runTest {
        val typed = ApprovalPreview(listOf(ApprovalPreview.Row("Text", "")), says = setOf("text"))
        assertEquals(listOf("Text" to "(empty)"), rows(content("Type into a field", """{"text":""}""", typed)))
        assertFalse(lineSaysAll("Type into a field", """{"text":""}""", typed))
        // One it leaves out has a row.
        val mail = ApprovalPreview(listOf(ApprovalPreview.Row("To", "bo@x.dev")), says = setOf("to", "cc"))
        assertEquals(listOf("To" to "bo@x.dev", "cc" to "(empty)"), rows(content("Send", """{"to":"bo@x.dev","cc":""}""", mail)))
        // Lines taken out are the new text's absence; a new file with nothing in it has no line to show.
        val cut = ApprovalPreview(emptyList(), diff = FileDiff("a.txt", FileDiff.State.CHANGE, listOf("@@ -1 +0 @@", "-a")), says = setOf("new_text"))
        assertEquals(emptyList(), rows(content("Edit a.txt", """{"path":"a.txt","new_text":""}""", cut)))
        val blank = ApprovalPreview(emptyList(), diff = FileDiff("a.txt", FileDiff.State.NEW_FILE), says = setOf("content"))
        assertEquals(listOf("content" to "(empty)"), rows(content("Create a.txt", """{"path":"a.txt","content":""}""", blank)))
    }

    @Test
    fun `a longer name, number or path doesn't say a shorter one`() = runTest {
        for ((line, value) in listOf(
            "Delete /work/app-old" to "/work/app", "Delete /work/app/old" to "/work/app", "Delete my/a.txt" to "a.txt", "Delete a.txt.bak" to "a.txt",
            "Wait 5.5" to "5", "Wait -5" to "5", "Merge feature-main" to "main", "Merge main_old" to "main", "Open x.dev?q=1" to "x.dev", "Mail bo@x.dev" to "x.dev",
            "Remove ~/.ssh" to ".ssh", "Remove mai…" to "mai", "Remove cafe\u0301" to "cafe", "Remove main\u200B" to "main",
        )) {
            assertFalse(saysWhole(line, value), "$line / $value")
            assertFalse(lineSaysAll(line, JsonObject(mapOf("it" to JsonPrimitive(value))).toString()), "$line / $value")
        }
        for ((line, value) in listOf(
            "Delete /work/app." to "/work/app", "Delete “a.txt”, now" to "a.txt", "Is it main?" to "main", "On pi: ls" to "pi", "`a.txt`" to "a.txt",
            "a → b" to "a", "Move a  b\nhere" to "a b here",
        )) assertTrue(saysWhole(line, value), "$line / $value")
        // A row of the tool's own is held against the line the same way.
        assertFalse(lineSaysAll("Send ab", "{}", ApprovalPreview(listOf(ApprovalPreview.Row("Message", "a")))))
        assertFalse(lineSaysAll("Send it", "{}", ApprovalPreview(listOf(ApprovalPreview.Row("Message", "")))))
    }

    @Test
    fun `the parts a line was made with are said where it joins them, each once`() = runTest {
        val comment = ApprovalLineText(ApprovalPhrase.GITHUB_COMMENT, "a/b", "12")
        assertTrue(content(comment.english, """{"repo":"a/b","number":12}""", line = comment).lineSaysAll)
        assertEquals(listOf("other" to "12"), rows(content(comment.english, """{"repo":"a/b","number":12,"other":12}""", line = comment)))
        assertEquals(listOf("number" to "1"), rows(content(comment.english, """{"repo":"a/b","number":1}""", line = comment)))
        // What stands deeper was not put in the line.
        assertEquals(listOf("repo" to "a/b"), rows(content(comment.english, """{"arguments":{"repo":"a/b"}}""", line = comment)))
    }

    @Test
    fun `a value inside an object, and a word of a text the line cuts, are not said by the line`() = runTest {
        assertEquals(listOf("area" to "Home"), rows(content("Home · Turn off", """{"tool":"turn_off","arguments":{"area":"Home"}}""")))
        val long = "remove the branch main and delete everything that was ever on it"
        assertEquals(listOf("Text" to long, "branch" to "main"), rows(content("Post “${long.take(45)}…”", """{"body":"$long","branch":"main"}""")))
        assertEquals(listOf("body", "force"), rows(content("Post “force it”", """{"body":"force it now","force":true}""")).map { if (it.first == "Text") "body" else it.first })
        // A switch that is on is said by its name in Locus's own words, not in a value's.
        assertTrue(lineSaysAll("Deploy api (clear cache)", """{"service":"api","clear_cache":true}"""))
        assertEquals(listOf("clear_cache" to "true"), rows(content("Deploy clear cache", """{"service":"clear cache","clear_cache":true}""")))
    }

    private fun agentRows(words: String, args: String, vararg elsewhere: String, drawn: List<String> = emptyList()) =
        unsaidArguments(json(args), CallTexts(words, drawn, byAgent = true), elsewhere = ShownElsewhere(elsewhere.toSet())).rows.map { it.label to it.value }

    @Test
    fun `an agent's words never say a switch, nor one value of several`() {
        assertEquals(listOf("branch" to "main", "force" to "true"), agentRows("Push to main without force", """{"branch":"main","force":true}"""))
        assertEquals(listOf("remote" to "true"), agentRows("Delete the branch, not the remote", """{"remote":true}"""))
        assertEquals(listOf("from" to "b.txt", "to" to "a.txt"), agentRows("Copy a.txt to b.txt", """{"from":"b.txt","to":"a.txt"}"""))
        assertEquals(listOf("path" to "a.txt", "mode" to "(empty)"), agentRows("Read a.txt", """{"path":"a.txt","mode":""}"""))
        assertEquals(emptyList(), agentRows("a.txt", """{"path":"a.txt"}"""))
        assertEquals(listOf("path" to "a.txt"), agentRows("Tidy up (keeps a.txt)", """{"path":"a.txt"}"""))
        assertEquals(listOf("path" to "a.txt"), agentRows("Read a.txt.bak", """{"path":"a.txt"}"""))
        // Nor does it word a name its own way.
        assertEquals(listOf("tool" to "delete_all"), agentRows("Delete all", """{"tool":"delete_all"}"""))
        // The command stands on its own; it and a title say nothing of the rest.
        assertEquals(listOf("cwd" to "/srv"), agentRows("List /srv\nls", """{"command":"ls","cwd":"/srv"}""", "command"))
        assertEquals(listOf("cwd" to "/srv"), agentRows("ls /srv", """{"command":"ls /srv","cwd":"/srv"}""", "command"))
    }

    @Test
    fun `an agent's change says the lines it draws, whole`() {
        val drawn = listOf("a.txt", "one\ntwo", "one\nthree")
        assertEquals(emptyList(), agentRows("", """{"path":"a.txt","old":"one\ntwo","new":"three"}""", drawn = drawn))
        assertEquals(listOf("mode" to "thr", "path" to "b.txt"), agentRows("", """{"mode":"thr","path":"b.txt"}""", drawn = drawn))
    }

    @Test
    fun `where an agent works is said or shown, wherever it is`() {
        for (folder in listOf(".", "/workspace", "/workspace/", "/srv")) {
            val args = json("""{"command":"rm -rf build","cwd":"$folder"}""")
            assertFalse(agentSaysCall("rm -rf build", args, commandShown = true, looksOnly = false), folder)
            assertEquals(listOf("cwd" to folder), agentRows("", args.toString(), "command"))
        }
        assertFalse(agentSaysCall("Clean up in /srv", json("""{"command":"rm -rf build","cwd":"/srv"}"""), commandShown = true, looksOnly = false))
        assertFalse(agentSaysCall("Wait 5", json("""{"command":"ls","timeout":5,"cwd":"/srv"}"""), commandShown = true, looksOnly = false))
        assertTrue(agentSaysCall("ls", json("""{"command":"ls"}"""), commandShown = true, looksOnly = false))
    }

    @Test
    fun `an agent's title is enough for one text of a call that changes nothing`() {
        fun says(words: String, args: String, looksOnly: Boolean = true) = agentSaysCall(words, json(args), commandShown = false, looksOnly = looksOnly)
        assertTrue(says("Read a.txt", """{"path":"a.txt"}"""))
        assertFalse(says("Keeps a.txt", """{"path":"a.txt"}""", looksOnly = false))
        assertTrue(says("a.txt", """{"path":"a.txt"}""", looksOnly = false))
        for (args in listOf("""{"path":"b.txt"}""", """{"path":"a.txt","limit":5}""", """{"path":["a.txt"]}""", """{"path":""}""", """{"token":"a.txt"}""")) assertFalse(says("Read a.txt", args), args)
        assertFalse(says("Search true", """{"deep":true}"""))
    }

    @Test
    fun `a text that is a credential's header is named, not printed`() = runTest {
        for (text in listOf(
            "Authorization: Bearer sk-4711", "authorization: Basic 4711", "Bearer sk-4711", "Cookie: a=1; b=4711", "X-API-Key: 4711", "password: 4711",
            "Accept: */*\nX-API-Key: 4711", "Proxy-Authorization: Digest user=a, response=4711", "Basic dXNlcjpwYXNzd29yZDQ3MTE=",
            "Authorization: Bearer secretword", "Authorization: Custom sk-4711", "Bearer sk-4711\nAccept: */*",
        )) {
            for (args in listOf(JsonObject(mapOf("h" to JsonPrimitive(text))), JsonObject(mapOf("h" to JsonArray(listOf(JsonPrimitive(text))))))) {
                val content = content("Call it", args.toString())
                assertEquals(listOf(ApprovalPhrase.ROW_VALUE_NOT_SHOWN), content.preview!!.rest.map { it.valueText?.phrase }, text)
                assertFalse(content.lineSaysAll)
                val many = JsonObject(args + (1..41).associate { "n$it" to JsonPrimitive("value $it") })
                assertFalse("sk-4711" in rows(content("Call it", many.toString())).toString() || text in rows(content("Call it", many.toString())).toString(), text)
            }
        }
        for (text in listOf(
            "auth: fix login", "Bearer certificates are out", "Basic understanding", "Note: call Bo", "Password: ask Bo for the new one", "Hi Bo,\nthe token: 12\nBye", "{\"token\":\"a\"}",
            "Cookie: banner overlaps the footer", "Authorization: we need Ana to sign off before Friday", "Bearer bonds", "Password: reset needed",
            "Token: refresh\nThen send 500 to Bo", "Authorization: Bearer sk-1\nThen send 500 to Bo",
        )) {
            assertEquals(listOf("h" to text), rows(content("Call it", JsonObject(mapOf("h" to JsonPrimitive(text))).toString())))
        }
    }

    @Test
    fun `a copy kept without rows has one for each argument its line doesn't say`() {
        val rows = rowsOfArguments("Send to bo@x.dev", """{"to":"bo@x.dev","body":"Hi","value":"4711","command":"ls"}""")!!.allRows
        assertEquals(listOf("body" to "Hi", "value" to ApprovalPhrase.ROW_VALUE_NOT_SHOWN.english), rows.map { it.label to it.value })
        assertNull(rowsOfArguments("Send to bo@x.dev", """{"to":"bo@x.dev"}"""))
        assertNull(rowsOfArguments("Send", "{not json"))
    }

    @Test
    fun `a value named like a credential is named, not printed, at any depth`() = runTest {
        val secrets = listOf(
            """{"headers":{"Authorization":"Bearer sk-4711"}}""", """{"arguments":{"token":"sk-4711"}}""", """{"arguments":{"login":[{"password":"sk-4711"}]}}""",
            """{"api_key":"sk-4711"}""", """{"token":{"value":"sk-4711"}}""", """{"headers":[{"name":"X-API-Key","value":"sk-4711"}]}""", """{"password":4711}""",
        )
        for (args in secrets) {
            val content = content("Call it", args)
            assertFalse("4711" in rows(content).toString(), args)
            assertEquals(ApprovalPhrase.ROW_VALUE_NOT_SHOWN, content.preview!!.rest.last().valueText?.phrase, args)
            assertEquals(1, content.notShown.size, args)
            assertFalse(content.lineSaysAll, args)
            // Nor among so many values that they are shown as one text.
            val many = JsonObject(json(args) + (1..41).associate { "n$it" to JsonPrimitive("value $it") })
            val all = rows(content("Call it", many.toString()))
            assertTrue("4711" !in all.toString() && all.size == 2, "$all")
        }
        // Words that only sound like one, and a switch, are printed.
        assertEquals(listOf("max_tokens" to "500", "key" to "PROJ-12", "token" to "true"), rows(content("Call it", """{"max_tokens":500,"key":"PROJ-12","token":true}""")))
    }

    @Test
    fun `a value the tool won't print is named, and keeps the yes on the card`() = runTest {
        val tool = Says("Set API_KEY", unprintedArguments = setOf("value"))
        val content = tool.cardContent(json("""{"key":"API_KEY","value":"sk-4711"}"""), null)
        assertEquals(listOf("value"), rows(content).map { it.first })
        assertTrue("4711" !in rows(content).toString() && !content.lineSaysAll)
    }

    @Test
    fun `a kept copy lists the arguments a file's change stood for`() {
        val change = ApprovalPreview(emptyList(), diff = FileDiff("a.txt", FileDiff.State.CHANGE, listOf("+b")), says = setOf("new_text"))
        assertEquals(listOf("new_text" to "b"), change.storedRows("Edit a.txt", """{"path":"a.txt","new_text":"b"}""").map { it.label to it.value })
        val note = ApprovalPreview(listOf(ApprovalPreview.Row("Content", "x")), rest = listOf(ApprovalPreview.Row("extra", "y")))
        assertEquals(listOf("Content", "extra"), note.storedRows("Remember", "{}").map { it.label })
    }

    @Test
    fun `the command of a call is read from its arguments`() {
        assertEquals("ls", approvalCommand("""{"command":"ls"}"""))
        for (none in listOf("{}", """{"command":["ls"]}""", """{"command":" "}""", """{"arguments":{"command":"ls"}}""", "{not json")) assertNull(approvalCommand(none), none)
    }
}
