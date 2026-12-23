package dev.locus.core.data.backup

import dev.locus.core.data.backup.ChatsFixture.Companion.string
import dev.locus.core.model.FoundTool
import dev.locus.core.model.Part
import dev.locus.core.model.ToolExtra
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The chats and rows of [ChatsFixture], a key planted in each place (#847). Chats `a` (Anthropic), `d` (Responses),
 * `e` (Gemini), `f` (Chat Completions) and `g` (a drafted connector) have tool calls; `c` holds no key at all.
 */
internal fun ChatsFixture.plant() {
    anthropic()
    clean()
    otherFormats()
    connector()
    everyPart()
    otherTables()
}

private const val THINKING_SIG = "EqQBCkYIBxgCKkBthinkingsignatureopaque0123456789abcdefABCDEF"

/** Chat `a`: a key the user typed, then Anthropic turns with thinking and a tool call; chat `b`: a key printed in a reply. */
private fun ChatsFixture.anthropic() {
    chat("a", title = "Deploy with ${key("conversations.title")}", systemPrompt = "You are Locus. Memory: the user's key is ${key("conversations.systemPrompt")}.")
    message("a", "USER", parts(Part.Text("Here is my key ${key("messages.user text")} for the deploy.")), search = "Here is my key ${key("messages.user text")} for the deploy.")
    val raw = """[{"type":"thinking","thinking":"Plan the listing.","signature":"$THINKING_SIG"},{"type":"text","text":"Listing."},""" +
        """{"type":"tool_use","id":"toolu_a1","name":"run_command","input":{"command":"ls"}}]"""
    message("a", "ASSISTANT", parts(Part.Text("Listing."), Part.ToolCall("toolu_a1", "run_command", """{"command":"ls"}""")), "ANTHROPIC_MESSAGES", raw, "Listing.")
    message("a", "TOOL", parts(Part.ToolResult("toolu_a1", "run_command", "app.py\nREADME.md")))
    message("a", "ASSISTANT", parts(Part.Text("Two files.")), "ANTHROPIC_MESSAGES", """[{"type":"thinking","thinking":"Done.","signature":"$THINKING_SIG"},{"type":"text","text":"Two files."}]""", "Two files.")

    chat("b")
    message("b", "USER", parts(Part.Text("Print my token")), search = "Print my token")
    val printed = key("messages.rawPayload anthropic")
    message("b", "ASSISTANT", parts(Part.Text("It is $printed.")), "ANTHROPIC_MESSAGES", """[{"type":"thinking","thinking":"Find it.","signature":"$THINKING_SIG"},{"type":"text","text":"It is $printed."}]""", "It is $printed.")
    message("b", "USER", parts(Part.Text("Thanks")), search = "Thanks")
    message("b", "ASSISTANT", parts(Part.Text("You're welcome.")), "ANTHROPIC_MESSAGES", """[{"type":"redacted_thinking","data":"opaqueRedactedData0123"},{"type":"text","text":"You're welcome."}]""", "You're welcome.")
}

/** Chat `c`: nothing to clean, so every row of it stays byte for byte. */
private fun ChatsFixture.clean() {
    chat("c", title = "Weekly groceries", systemPrompt = "You are Locus.")
    message("c", "USER", parts(Part.Text("What should I buy for pancakes?")), search = "What should I buy for pancakes?")
    message("c", "ASSISTANT", parts(Part.Text("Flour, eggs and milk.")), "ANTHROPIC_MESSAGES", """[{"type":"thinking","thinking":"Pancakes.","signature":"$THINKING_SIG"},{"type":"text","text":"Flour, eggs and milk."}]""", "Flour, eggs and milk.")
}

/** Chats `d` (Responses), `e` (Gemini) and `f` (Chat Completions), each with a call and its result. */
private fun ChatsFixture.otherFormats() {
    chat("d")
    message("d", "USER", parts(Part.Text("Log in")), search = "Log in")
    val token = "plain" + "Value99Token"
    keys["messages.toolCall under a key name"] = token
    val args = """{"url":"https://example.com/login","token":"$token"}"""
    val responses = """[{"type":"reasoning","id":"rs_1","summary":[],"encrypted_content":"gAAAAopaque"},{"type":"function_call","id":"fc_1","call_id":"call_d1","name":"fetch_url","arguments":${string(args)}}]"""
    message("d", "ASSISTANT", parts(Part.ToolCall("call_d1", "fetch_url", args)), "OPENAI_RESPONSES", responses)
    message("d", "TOOL", parts(Part.ToolResult("call_d1", "fetch_url", """{"status":200,"body":"Welcome back, session ${key("messages.toolResult json")}"}""")))

    chat("e")
    message("e", "USER", parts(Part.Text("Check AWS")), search = "Check AWS")
    val aws = "AKIA" + "QWERTYUIOPAS1234"
    keys["messages.rawPayload gemini"] = aws
    val gemini = """{"parts":[{"text":"Your id is $aws."},{"functionCall":{"name":"run_command","args":{"command":"aws sts get-caller-identity"},"id":"g1"},"thoughtSignature":"CiQBopaque"}],"callIds":["call_e1"]}"""
    message("e", "ASSISTANT", parts(Part.Text("Your id is $aws."), Part.ToolCall("call_e1", "run_command", """{"command":"aws sts get-caller-identity"}""")), "GEMINI", gemini, "Your id is $aws.")
    message("e", "TOOL", parts(Part.ToolResult("call_e1", "run_command", "{}")))

    chat("f")
    message("f", "USER", parts(Part.Text("Think")), search = "Think")
    val reasoning = """{"reasoning_replay":{"source":"api.deepseek.com|deepseek-chat","text":"The key is ${key("messages.rawPayload chat reasoning")}.","field":"reasoning_content"}}"""
    message("f", "ASSISTANT", parts(Part.Reasoning("The key is ${key("messages.rawPayload chat reasoning")}."), Part.ToolCall("call_f1", "run_command", """{"command":"date"}""")), "OPENAI_CHAT", reasoning)
    message("f", "TOOL", parts(Part.ToolResult("call_f1", "run_command", "Mon")))
}

/** Chat `g`: the agent drafts a local server whose command line has a password, which later messages repeat. */
private fun ChatsFixture.connector() {
    chat("g")
    val connector = """{"id":"srv","kind":"mcp","name":"Srv","description":"Local MCP server, run in Linux.","local":{"command":"npx -y srv --api-key $connectorPassword","args":["--port","8080"]}}"""
    val args = JsonObject(mapOf("connector_json" to JsonPrimitive(connector))).toString()
    keys["connector command line"] = connectorPassword
    message("g", "USER", parts(Part.Text("Add the srv server")), search = "Add the srv server")
    message("g", "ASSISTANT", parts(Part.ToolCall("call_g1", "connector_create", args)), "ANTHROPIC_MESSAGES",
        """[{"type":"tool_use","id":"call_g1","name":"connector_create","input":$args}]""")
    val result = "Drafted local MCP server “srv” (runs `npx -y srv --api-key $connectorPassword` in Linux). Tell the user to review it in Library → Connectors."
    message("g", "TOOL", parts(Part.ToolResult("call_g1", "connector_create", result)))
    message("g", "USER", parts(Part.Text("I used $connectorPassword before, is that fine?")), search = "I used $connectorPassword before, is that fine?")
    audit("g", "call_g1", "connector_create", args, result)
    insert("proposals", mapOf("id" to "p-g", "conversationId" to "g", "source" to "Nightly", "callId" to "call_g1", "toolName" to "connector_create", "argumentsJson" to args, "summary" to "Draft a connector", "flags" to "", "taintSources" to "", "createdAt" to 1L, "expiresAt" to 2L, "status" to "PENDING"))
}

/** Chat `h`: every kind of part with text, each with its own key. */
private fun ChatsFixture.everyPart() {
    chat("h")
    message("h", "USER", parts(Part.Text("See attached"), Part.Attachment("notes-${key("attachment name")}.txt", "text/plain", "/data/x/inbox/notes.txt", "inbox/notes.txt", 10)), search = "notes-${key("attachment name")}.txt See attached")
    val found = FoundTool("lookup", "Looks up ${key("foundTools description")}", JsonObject(mapOf("type" to JsonPrimitive("object"), "description" to JsonPrimitive("Uses ${key("foundTools schema")}"))))
    message(
        "h", "ASSISTANT",
        parts(Part.Reasoning("Thinking about ${key("reasoning")}"), Part.FoundTools(listOf(found)), Part.Text("Here: $vaultValue"), Part.ToolCall("call_h1", "fill_form", """{"fields":[{"name":"Password","value":"${"pass" + "word7Zebra"}"}]}""")),
        "OPENAI_RESPONSES", null, "Here: $vaultValue",
    )
    keys["vault value"] = vaultValue
    keys["form field"] = "pass" + "word7Zebra"
    message(
        "h", "TOOL",
        parts(Part.ToolResult("call_h1", "fill_form", "Filled with ${key("toolResult text")}", extras = listOf(ToolExtra.Link("https://x.example/cb?code=${"Zc0de" + "Value42"}", "Open ${key("link label")}")))),
    )
    keys["link url code"] = "Zc0de" + "Value42"
    message(
        "h", "USER",
        parts(Part.Checkpoint("Summary mentions ${key("checkpoint summary")}", 3, recentUserMessages = listOf("I said ${key("checkpoint recent")}"), todos = "- rotate ${key("checkpoint todos")}")),
    )
}

/** A key in every other table with text. */
private fun ChatsFixture.otherTables() {
    audit("h", "call_h2", "http_request", """{"headers":{"Authorization":"Bearer ${key("audit arguments")}"}}""", "OK ${key("audit result")}")
    insert("scheduled_tasks", mapOf("id" to "t1", "title" to "Rotate ${key("task title")}", "prompt" to "Use ${key("task prompt")}", "intervalMinutes" to 60L, "enabled" to true, "createdAt" to 1L, "lastSummary" to "Used ${key("task summary")}", "triggerJson" to """{"type":"ntfy","topic":"t","note":"${key("task trigger")}"}""", "triggerStateJson" to """{"cursor":"${key("task trigger state")}"}"""))
    insert("trigger_events", mapOf("id" to "e1", "taskId" to "t1", "source" to "NTFY", "receivedAt" to 1L, "title" to "ntfy: ${key("event title")}", "payload" to "Body ${key("event payload")}", "decision" to "STARTED", "detail" to "d ${key("event detail")}"))
    insert("task_runs", mapOf("id" to "r1", "conversationId" to "h", "startedAt" to 1L, "detail" to "Failed with ${key("run detail")}"))
    insert("projects", mapOf("id" to "p1", "name" to "Proj ${key("project name")}", "folder" to "projects/p1", "memoryScope" to "PROJECT", "createdAt" to 1L, "updatedAt" to 1L))
    val pem = "-----BEGIN " + "PRIVATE KEY-----\n+MIIEvQIBADANBgkqhkiG9w0BAQEFAASCPEMBODYLINE\n+-----END " + "PRIVATE KEY-----"
    keys["diff private key body"] = "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCPEMBODYLINE"
    insert("file_changes", mapOf("conversationId" to "h", "turnId" to "h-t", "path" to ".env", "callId" to "c", "toolName" to "write_file", "existedBefore" to false, "isDirectory" to false, "afterSha256" to "ab".repeat(32), "afterExists" to true, "added" to 4L, "removed" to 0L, "diff" to "@@ -0,0 +1,4 @@\n+API=${key("diff line")}\n+$pem", "binary" to false, "createdAt" to 1L, "updatedAt" to 1L))
    insert("proposals", mapOf("id" to "p1", "conversationId" to "h", "source" to "Nightly ${key("proposal source")}", "callId" to "c9", "toolName" to "send_email", "argumentsJson" to """{"body":"Here is ${key("proposal arguments")}"}""", "summary" to "Send ${key("proposal summary")}", "reason" to "Because ${key("proposal reason")}", "flags" to "", "taintSources" to "", "previewJson" to """[{"label":"Body","value":"${key("proposal preview")}"}]""", "createdAt" to 1L, "expiresAt" to 2L, "status" to "DONE", "outcome" to "Sent ${key("proposal outcome")}"))
    insert("external_agent_chats", mapOf("conversationId" to "h", "agentId" to "claude-code", "cwd" to "/workspace", "transcript" to """{"items":[{"type":"user","key":"u1","text":"use ${key("transcript")}","at":1}],"next":2}""", "createdAt" to 1L, "updatedAt" to 1L))
    insert("reach_me_outbox", mapOf("id" to "o1", "channel" to "TELEGRAM", "title" to "T ${key("outbox title")}", "body" to "B ${key("outbox body")}", "state" to "WAITING", "lastError" to "E ${key("outbox error")}"))
}
