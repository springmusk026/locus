package dev.locus.screenshots

import android.app.Activity
import android.app.Application
import android.app.UiModeManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.onNodeWithTag
import dev.locus.feature.chat.COMPOSER_TAG
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import dagger.hilt.android.testing.HiltAndroidTest
import dev.locus.MainActivity
import dev.locus.core.agent.ProposalDraft
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.acp.ExternalLauncher
import dev.locus.core.data.needsyou.ProposalOrigin
import dev.locus.core.data.needsyou.ProposalRepository
import dev.locus.core.data.repository.LibraryRepository
import dev.locus.core.data.tasks.TaskRepository
import dev.locus.core.database.AuditDao
import dev.locus.core.database.AuditEntity
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReplyInfo
import dev.locus.core.model.Role
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.ToolPolicy
import dev.locus.core.terminal.TerminalSessions
import dev.locus.testing.FakeModel
import dev.locus.testing.FakeRequest
import dev.locus.testing.Gate
import dev.locus.testing.LocusTest
import dev.locus.testing.awaitText
import dev.locus.testing.send
import dev.locus.testing.shows
import dev.locus.testing.tap
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import java.io.File
import java.util.UUID
import javax.inject.Inject

/**
 * The store and README screenshots (docs/screenshots/README.md): each test seeds demo content (a
 * scripted model, demo chats and files, an in-process coding agent; no keys, nothing personal),
 * opens one screen and saves it with screencap to [SHOT_DIR] on the phone.
 *
 * Skipped unless the run asks for it with the instrumentation argument `storeScreenshots=true`, so
 * the nightly instrumentation suite never runs it.
 */
@HiltAndroidTest
class StoreScreenshotsTest : LocusTest() {
    /** Before everything else (the data wipe included): skips the class unless screenshots were asked for. */
    @get:Rule(order = -1)
    val onlyWhenAsked: TestRule = TestRule { base: Statement, _: Description ->
        object : Statement() {
            override fun evaluate() {
                assumeTrue("Run with -Pandroid.testInstrumentationRunnerArguments.storeScreenshots=true", asked())
                base.evaluate()
            }
        }
    }

    @get:Rule(order = 3)
    val compose = createEmptyComposeRule()

    @Inject lateinit var tasks: TaskRepository
    @Inject lateinit var proposals: ProposalRepository
    @Inject lateinit var externalAgents: ExternalAgents
    @Inject lateinit var linux: LinuxEnvironment
    @Inject lateinit var terminals: TerminalSessions
    @Inject lateinit var agentHome: AgentHome
    @Inject lateinit var library: LibraryRepository
    @Inject lateinit var auditDao: AuditDao

    override val seedProvider = false

    override val toolPolicies: Map<String, ToolPolicy> = mapOf(
        "write_file" to ToolPolicy.ALLOW,
        "edit_file" to ToolPolicy.ALLOW,
        "send_file" to ToolPolicy.ALLOW,
        "browser_open" to ToolPolicy.ALLOW,
    )

    private val scenarios = mutableListOf<ActivityScenario<*>>()

    /**
     * Keeps Locus's own window on and in front for the shots, even if the phone locked itself meanwhile:
     * the activity is shown over the lock screen (as an alarm is) without unlocking the phone, and only
     * while this test runs.
     */
    private val inFront = object : Application.ActivityLifecycleCallbacks {
        @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
        override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
            activity.setShowWhenLocked(true)
            activity.setTurnScreenOn(true)
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
    private var fakeCredentials: File? = null

    @Before
    fun seedDemo() {
        (context.applicationContext as Application).registerActivityLifecycleCallbacks(inFront)
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(UiModeManager::class.java).setApplicationNightMode(UiModeManager.MODE_NIGHT_YES)
        FakeModel.modelLists = { path ->
            when {
                path.startsWith("/anthropic/") -> modelList(CLAUDE_MODELS)
                path.startsWith("/openai/") -> modelList(GPT_MODELS)
                else -> null
            }
        }
        runBlocking {
            settingsStore.updateData {
                it.copy(
                    providers = listOf(CLAUDE, OPENAI, ON_PHONE),
                    defaultProviderId = CLAUDE.id,
                    onboardingDone = true,
                    autoTitle = false,
                    suggestFollowUps = false,
                    reflectAfterTasks = false,
                    toolPolicies = toolPolicies,
                )
            }
        }
    }

    @After
    fun cleanUp() {
        scenarios.forEach { runCatching { it.close() } }
        (context.applicationContext as Application).unregisterActivityLifecycleCallbacks(inFront)
        fakeCredentials?.delete()
    }

    // --- The screens ---

    /** A normal chat: the agent writes a script, sends the files (the compact Files list) and explains the code. */
    @Test
    fun chatWithCode() {
        // The files are there already, so the turn's card is the Files list rather than a Changes card.
        workspace.writeText(workspace.resolve("expenses/summarize.py"), SUMMARIZE_PY)
        workspace.writeText(workspace.resolve("expenses/sample.csv"), SAMPLE_CSV)
        workspace.writeText(workspace.resolve("expenses/README.md"), "# Expense summary\n\nRun `python3 summarize.py sample.csv`.\n")
        val chat = demoChat("Expense summary")
        FakeModel.script { r ->
            when (r.toolResults) {
                0 -> toolCalls(
                    Triple("s1", "send_file", args("path" to "expenses/summarize.py")),
                    Triple("s2", "send_file", args("path" to "expenses/sample.csv")),
                    Triple("s3", "send_file", args("path" to "expenses/README.md")),
                )
                else -> FakeModel.text(CHAT_CODE_REPLY).withUsage(14_820, 412)
            }
        }
        launch(chatIntent(chat))
        compose.send("Send me the expense summary script with its sample, and explain how it works")
        hideKeyboard()
        awaitRunEnd(chat)
        compose.awaitText("3 files")
        shot("chat-code")
    }

    /** A Claude coding-agent chat: plan, tool steps with a diff and test output, and a permission card. */
    @Test
    fun codingAgent() {
        ensureLinux()
        // The phone check for Claude's sign-in is a non-empty credentials file in Locus's Linux; a placeholder stands in.
        fakeCredentials = File(context.filesDir, "linux/alpine/root/.claude/.credentials.json").apply {
            parentFile?.mkdirs()
            writeText("{}")
        }
        workspace.writeText(workspace.resolve("shop-app/app/src/main/java/shop/LoginViewModel.kt"), LOGIN_VM_AFTER)
        ExternalAgents::class.java.getDeclaredField("launcher").apply { isAccessible = true }
            .set(externalAgents, ExternalLauncher { _, _, scope -> FakeCodingAgent(scope) { codingTurn() } })
        val chat = runBlocking { externalAgents.create("claude-acp", projectId = null, hostId = null, title = "Fix the flaky login test") }
        launch(chatIntent(chat))
        waitUntil("the agent's session", 60_000) { externalAgents.open(chat) != null }
        runBlocking { externalAgents.open(chat)!!.send("LoginViewModelTest fails about one run in five. Find out why and fix it.") }
        compose.awaitText("Allow", 60_000)
        // A message sent while Claude works waits in the queue above the box.
        runBlocking { externalAgents.open(chat)!!.send("Then run the whole unit test suite") }
        compose.awaitText("whole unit test suite")
        hideKeyboard()
        shot("coding-agent")
    }

    /** Home with Needs you: a live approval, a question, a scheduled task's proposal and its unread result. */
    @Test
    fun needsYou() {
        seedHistory()
        val taskId = runBlocking {
            tasks.create("Morning briefing", "Summarise my calendar and the weather", intervalMinutes = 1440, firstRunDelayMillis = DAY, firstRunMinuteOfDay = 7 * 60)
        }
        val briefing = demoChat("Scheduled: Morning briefing")
        runBlocking {
            tasks.recordRun(taskId, briefing, "3 meetings today, the first at 9:30. Rain after 4 pm; take an umbrella.", TaskRunOutcome.DONE)
            proposals.record(
                ProposalOrigin(taskId, "Morning briefing"),
                ProposalDraft(
                    conversationId = briefing,
                    callId = "p1",
                    toolName = "write_file",
                    argumentsJson = args("path" to "notes/today.md", "content" to "- 9:30 design review\n- 13:00 lunch with Sam\n- 16:00 dentist\n"),
                    summary = "Write notes/today.md",
                    reason = "Save today's agenda so you can check it offline.",
                    flags = emptySet(),
                    taintSources = emptySet(),
                    preview = null,
                ),
            )
        }
        runBlocking { settingsStore.updateData { it.copy(toolPolicies = toolPolicies + ("write_file" to ToolPolicy.ASK)) } }
        val cleanup = demoChat("Tidy the Downloads folder")
        val trip = demoChat("Plan a weekend in Lisbon")
        FakeModel.script { r ->
            when {
                "Lisbon" in r.lastUserText -> FakeModel.toolCall("q1", "ask_user", """{"question":"Which weekend works for you?","options":["Jan 9–11","Jan 16–18","Jan 23–25"],"allow_other":true}""")
                else -> FakeModel.toolCall("a1", "write_file", args("path" to "Downloads/README.md", "content" to "Sorted into folders by type.\n"))
            }
        }
        launch(chatIntent(cleanup))
        compose.send("Sort my Downloads folder into subfolders by file type")
        compose.awaitText("Create Downloads/README.md")
        launch(chatIntent(trip))
        compose.send("Plan a weekend in Lisbon for two: food, views and one day trip")
        compose.awaitText("Which weekend")
        hideKeyboard()
        backToHome()
        compose.awaitText("Needs you")
        shot("needs-you")
    }

    /** Two researcher helpers working in parallel, waited for, with the answer still being written. */
    @Test
    fun subagents() {
        workspace.writeText(workspace.resolve("phones/specs.md"), PHONE_SPECS)
        val chat = demoChat("Compare two phones for travel")
        val answer = Gate()
        FakeModel.script { r ->
            if (r.isHelper) {
                when (r.toolResults) {
                    0 -> FakeModel.toolCall("h1", "read_file", args("path" to "phones/specs.md"))
                    else -> FakeModel.text(if ("battery" in r.lastUserText) HELPER_BATTERY else HELPER_CAMERA).withUsage(9_400, 380)
                }
            } else {
                when (r.toolResults) {
                    0 -> toolCalls(
                        Triple("sp1", "agent_spawn", """{"type":"researcher","task":"Compare battery life and charging of the two phones in phones/specs.md","background":true}"""),
                        Triple("sp2", "agent_spawn", """{"type":"researcher","task":"Compare the cameras of the two phones in phones/specs.md, low light especially","background":true}"""),
                    )
                    2 -> FakeModel.toolCall("wt", "agent_wait", "{}")
                    else -> {
                        answer.pass()
                        FakeModel.text("Both helpers reported back.")
                    }
                }
            }
        }
        launch(chatIntent(chat))
        compose.send("Use two researcher helpers in parallel: one compares battery life, the other the cameras of the phones in phones/specs.md. Then recommend one for travel.")
        hideKeyboard()
        answer.awaitReached(90_000)
        // Opened again from its link, so the screen shows the stored turn as it stands.
        launch(chatIntent(chat))
        compose.awaitText("Use two researcher helpers")
        // The reopened chat brings back the sent text as a draft; empty the box, and open the turn's steps.
        compose.onNodeWithTag(COMPOSER_TAG).performTextClearance()
        hideKeyboard()
        device.wait(Until.findObject(By.desc("Show steps")), 20_000)?.click()
        Thread.sleep(2_000)
        shot("subagents")
        answer.open()
    }

    /** The Linux terminal with two tabs and the extra-keys row. */
    @Test
    fun terminal() {
        ensureLinux()
        workspace.writeText(workspace.resolve("expenses/summarize.py"), SUMMARIZE_PY)
        workspace.writeText(workspace.resolve("expenses/sample.csv"), SAMPLE_CSV)
        launch(Intent(context, MainActivity::class.java).setAction(ACTION_WORKSPACE))
        compose.awaitText("Open terminal")
        device.wait(Until.findObject(By.text("Open terminal")), 20_000).click()
        compose.awaitText("Shell 1")
        // Commands go through the terminal's own sessions, never as key presses: typed keys that miss the
        // terminal view would land in Android's type-to-search.
        waitUntil("the first shell", 20_000) { terminals.selected.value?.let(terminals::session) != null }
        Thread.sleep(2_000)
        runOnMain { terminals.session(terminals.selected.value!!)!!.write("top -b -n 1 | head -n 14\r") }
        runBlocking { terminals.open("cd /workspace/expenses && cat /etc/alpine-release && ls -l && head -n 4 sample.csv") }
        compose.awaitText("Shell 2")
        Thread.sleep(3_000)
        shot("terminal")
    }

    /** The workspace: the Linux card, folders and files. */
    @Test
    fun workspaceFiles() {
        ensureLinux()
        listOf(
            "expenses/summarize.py" to SUMMARIZE_PY,
            "expenses/sample.csv" to SAMPLE_CSV,
            "phones/specs.md" to PHONE_SPECS,
            "trips/lisbon.md" to "# Lisbon\n\n- Day 1: Alfama, Miradouro da Senhora do Monte\n- Day 2: Sintra\n",
            "notes/today.md" to "- 9:30 design review\n",
            "site/index.html" to "<!doctype html><title>Demo</title><h1>Hello</h1>\n",
            "report.md" to "# Weekly report\n\nAll tasks on track.\n",
            "budget.csv" to "month,total\n2026-10,1830.20\n2026-11,1712.45\n",
            "hello.py" to "print(\"Hello from Locus\")\n",
        ).forEach { (path, text) -> workspace.writeText(workspace.resolve(path), text) }
        launch(Intent(context, MainActivity::class.java).setAction(ACTION_WORKSPACE))
        compose.awaitText("Open terminal")
        Thread.sleep(2_000)
        shot("workspace")
    }

    /** The agent's browser above the chat, on a real public page. */
    @Test
    fun browserPanel() {
        val chat = demoChat("Reading CSV files in Python")
        FakeModel.script { r ->
            when (r.toolResults) {
                0 -> FakeModel.toolCall("b1", "browser_open", """{"url":"$BROWSER_URL"}""")
                else -> FakeModel.text(BROWSER_REPLY).withUsage(18_240, 296)
            }
        }
        launch(chatIntent(chat))
        compose.send("Open the docs for csv.DictReader and tell me what happens with missing columns")
        hideKeyboard()
        awaitRunEnd(chat, 90_000)
        if (!compose.shows("Full screen")) tapDescribed("Browser")
        compose.awaitText("Full screen")
        Thread.sleep(3_000)
        shot("browser-panel")
    }

    /** The model sheet: providers, the chosen provider's models and the on-device model. */
    @Test
    fun modelPicker() {
        val chat = demoChat("Draft a reply to the landlord")
        runBlocking {
            val now = System.currentTimeMillis()
            conversations.append(message(chat, Role.USER, "Draft a polite reply to my landlord about fixing the heating", now - 60_000))
            conversations.append(message(chat, Role.ASSISTANT, LANDLORD_REPLY, now - 50_000, CLAUDE, "claude-opus-5-5", 3_120, 240))
        }
        launch(chatIntent(chat))
        compose.awaitText("Kind regards")
        tapDescribed("Model")
        compose.awaitText("On this phone")
        Thread.sleep(2_000)
        shot("model-picker")
    }

    /** Library → Connectors with remote MCP servers. */
    @Test
    fun connectors() {
        listOf(
            Triple("linear", "Linear", "https://mcp.linear.app/mcp"),
            Triple("notion", "Notion", "https://mcp.notion.com/mcp"),
            Triple("sentry", "Sentry", "https://mcp.sentry.dev/mcp"),
            Triple("github", "GitHub", "https://api.githubcopilot.com/mcp/"),
            Triple("context7", "Context7", "https://mcp.context7.com/mcp"),
        ).forEach { (id, name, url) ->
            agentHome.addConnector(Connector(id = id, kind = "mcp", name = name, description = "Remote MCP server · ${url.substringAfter("://").substringBefore('/')}", baseUrl = url, createdBy = "user"))
        }
        library.refresh()
        launch(mainIntent())
        compose.tap("Library")
        compose.tap("Connectors")
        compose.awaitText("Linear")
        Thread.sleep(1_500)
        shot("connectors")
    }

    /** Insights over a week of demo usage, with Activity and Tasks from the same data. */
    @Test
    fun insightsActivityTasks() {
        seedHistory()
        seedUsage()
        runBlocking {
            tasks.create("Morning briefing", "Summarise my calendar and the weather", intervalMinutes = 1440, firstRunDelayMillis = DAY, firstRunMinuteOfDay = 7 * 60)
            tasks.create("Weekly expenses", "Run expenses/summarize.py and send me the totals", intervalMinutes = 7 * 1440, firstRunDelayMillis = DAY, firstRunMinuteOfDay = 18 * 60)
            tasks.create("Check the build", "Tell me if the nightly build on main failed", intervalMinutes = 1440, firstRunDelayMillis = DAY, firstRunMinuteOfDay = 6 * 60)
        }
        launch(Intent(context, MainActivity::class.java).setAction(ACTION_INSIGHTS))
        compose.awaitText("Counted on this phone")
        Thread.sleep(1_500)
        shot("insights")
        backToHome()
        compose.tap("Activity")
        compose.awaitText("actions")
        Thread.sleep(1_500)
        shot("activity")
        backToHome()
        compose.tap("Tasks")
        compose.awaitText("Weekly expenses")
        Thread.sleep(1_500)
        shot("tasks")
    }

    // --- Seeding ---

    /** Finished chats on several models, spread over the past week, for home's lists and Insights. */
    private fun seedHistory() = runBlocking {
        val now = System.currentTimeMillis()
        HISTORY.forEachIndexed { i, (title, question, reply) ->
            val id = demoChat(title)
            val at = now - (i + 1) * 5 * HOUR
            val (provider, model) = MODELS_IN_USE[i % MODELS_IN_USE.size]
            conversations.append(message(id, Role.USER, question, at))
            conversations.append(message(id, Role.ASSISTANT, reply, at + 20_000, provider, model, 2_400L + i * 310, 4_000L + i * 900))
            if (i == 0) conversations.setPinned(id, true)
        }
    }

    /** A week of replies and tool calls, so Insights and Activity have something to count. */
    private fun seedUsage() = runBlocking {
        val now = System.currentTimeMillis()
        val chats = (0 until 6).map { demoChat(HISTORY[it].first + " (follow-up)") }
        var n = 0
        for (day in 6 downTo 0) {
            repeat(4 + (6 - day) * 3) { k ->
                val at = now - day * DAY - k * 17 * 60_000L
                val (provider, model) = MODELS_IN_USE[(day + k) % MODELS_IN_USE.size]
                val chat = chats[(day + k) % chats.size]
                conversations.append(
                    message(chat, Role.ASSISTANT, "Done.", at, provider, model, 1_800L + k * 120, 3_000L + (k % 5) * 1_100, input = 9_000 + k * 1_700, output = 220 + k * 40),
                )
                val (tool, argsJson) = TOOL_CALLS[n % TOOL_CALLS.size]
                auditDao.insert(
                    AuditEntity(
                        id = UUID.randomUUID().toString(), conversationId = chat, callId = "c$n", toolName = tool, argumentsJson = argsJson,
                        decision = if (n % 9 == 4) ApprovalDecision.USER_APPROVED.name else ApprovalDecision.AUTO_ALLOWED.name,
                        resultPreview = "OK", isError = n % 13 == 7, startedAt = at - 2_000, finishedAt = at - 1_200,
                    ),
                )
                n++
            }
        }
    }

    private fun message(
        chat: String,
        role: Role,
        text: String,
        at: Long,
        provider: ProviderConfig? = null,
        model: String? = null,
        firstTokenMs: Long = 0,
        totalMs: Long = 0,
        input: Int = 12_400,
        output: Int = 380,
    ) = Message(
        id = UUID.randomUUID().toString(),
        conversationId = chat,
        role = role,
        parts = listOf(Part.Text(text)),
        createdAt = at,
        usage = if (role == Role.ASSISTANT) TokenUsage(input = input, output = output, cacheRead = input * 7 / 10) else null,
        reply = if (role == Role.ASSISTANT) ReplyInfo(provider?.id, model, firstTokenMs, totalMs) else null,
    )

    private suspend fun FakeCodingAgent.codingTurn() {
        update(buildJsonObject {
            put("sessionUpdate", "plan")
            put("entries", buildJsonArray {
                add(planEntry("Find why the test is flaky", "completed"))
                add(planEntry("Make the view model's dispatcher injectable", "completed"))
                add(planEntry("Update the test to use a test dispatcher", "in_progress"))
            })
        })
        say("I'll read the test and the view model first.\n\n")
        tool("t1", "Read LoginViewModelTest.kt", "read", "$PROJECT/app/src/test/java/shop/LoginViewModelTest.kt")
        tool("t2", "Read LoginViewModel.kt", "read", "$PROJECT/app/src/main/java/shop/LoginViewModel.kt")
        say("`login()` launches on `Dispatchers.Default`, so the test's assertion races the coroutine. I'll inject the dispatcher.\n\n")
        update(buildJsonObject {
            put("sessionUpdate", "tool_call")
            put("toolCallId", "t3")
            put("title", "Edit LoginViewModel.kt")
            put("kind", "edit")
            put("status", "completed")
            put("content", buildJsonArray { add(diff("$PROJECT/app/src/main/java/shop/LoginViewModel.kt", LOGIN_VM_BEFORE, LOGIN_VM_AFTER)) })
        })
        update(buildJsonObject {
            put("sessionUpdate", "tool_call")
            put("toolCallId", "t4")
            put("title", "./gradlew :app:testDebugUnitTest --tests LoginViewModelTest")
            put("kind", "execute")
            put("status", "completed")
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", "content")
                    put("content", buildJsonObject { put("type", "text"); put("text", "LoginViewModelTest > rejectsEmptyPassword PASSED\nLoginViewModelTest > logsIn PASSED\n\nBUILD SUCCESSFUL in 38s") })
                })
            })
        })
        say("The view model passes now. Next, the test needs a test dispatcher.")
        request(
            101,
            "session/request_permission",
            buildJsonObject {
                put("sessionId", FakeCodingAgent.SESSION)
                put("toolCall", buildJsonObject {
                    put("toolCallId", "t5")
                    put("title", "Edit LoginViewModelTest.kt")
                    put("kind", "edit")
                    put("status", "pending")
                    put("content", buildJsonArray { add(diff("$PROJECT/app/src/test/java/shop/LoginViewModelTest.kt", TEST_BEFORE, TEST_AFTER)) })
                })
                put("options", buildJsonArray {
                    add(option("allow", "Allow", "allow_once"))
                    add(option("always", "Always allow edits", "allow_always"))
                    add(option("reject", "Reject", "reject_once"))
                })
            },
        )
        // The turn waits on the answer; the screenshot is taken meanwhile.
        kotlinx.coroutines.awaitCancellation()
    }

    private fun FakeCodingAgent.say(text: String) = update(buildJsonObject {
        put("sessionUpdate", "agent_message_chunk")
        put("content", buildJsonObject { put("type", "text"); put("text", text) })
    })

    private fun FakeCodingAgent.tool(id: String, title: String, kind: String, path: String) = update(buildJsonObject {
        put("sessionUpdate", "tool_call")
        put("toolCallId", id)
        put("title", title)
        put("kind", kind)
        put("status", "completed")
        put("locations", buildJsonArray { add(buildJsonObject { put("path", path) }) })
    })

    private fun planEntry(content: String, status: String) = buildJsonObject { put("content", content); put("status", status); put("priority", "medium") }

    private fun diff(path: String, old: String, new: String) = buildJsonObject { put("type", "diff"); put("path", path); put("oldText", old); put("newText", new) }

    private fun option(id: String, name: String, kind: String) = buildJsonObject { put("optionId", id); put("name", name); put("kind", kind) }

    // --- Helpers ---

    /** A new chat on the demo Anthropic provider. */
    private fun demoChat(title: String): String = runBlocking {
        conversations.create(CLAUDE.id).id.also { conversations.rename(it, title) }
    }

    private fun ensureLinux() = runBlocking {
        if (linux.status.value !is dev.locus.core.linux.LinuxStatus.Ready) linux.ensureInstalled()
    }

    private fun chatIntent(chatId: String): Intent = dev.locus.core.data.agent.OpenChatLink.attach(context, mainIntent(), chatId)

    /** Opens Locus with [intent] ([inFront] keeps it on screen). */
    private fun launch(intent: Intent) {
        device.wakeUp()
        scenarios += ActivityScenario.launch<MainActivity>(intent)
    }

    private fun tapDescribed(description: String) {
        val matcher = hasContentDescription(description, substring = true) and hasClickAction()
        compose.waitUntil(20_000) { compose.onAllNodes(matcher).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
        compose.onAllNodes(matcher).onFirst().performClick()
    }

    /** A touch on home's title, which does nothing but leave touch mode on. */
    private fun clickHomeTitle() {
        device.findObject(By.text("Locus"))?.let { title ->
            title.click()
            Thread.sleep(300)
        }
    }

    /** Back until home's doors show (a chat link or a launch action opens on top of home). */
    private fun backToHome() {
        repeat(5) {
            if (compose.shows("Library") && compose.shows("Insights")) return
            device.pressBack()
            Thread.sleep(800)
            // A key press turns on focus highlights; a touch turns them off again.
            if (compose.shows("Library")) clickHomeTitle()
        }
        compose.awaitText("Library")
    }

    private fun hideKeyboard() = runOnMain {
        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull()?.let { activity ->
            activity.window.insetsController?.hide(WindowInsets.Type.ime())
            activity.currentFocus?.clearFocus()
        }
    }

    /** Lets the screen settle, then saves it on the phone as [name].png. */
    private fun shot(name: String) {
        hideKeyboard()
        Thread.sleep(SETTLE_MS)
        device.executeShellCommand("mkdir -p $SHOT_DIR")
        device.executeShellCommand("screencap -p $SHOT_DIR/$name.png")
    }

    private val FakeRequest.isHelper: Boolean get() = messages.firstOrNull()?.get("content").toString().contains("You are a helper agent")

    private fun String.withUsage(input: Int, output: Int): String {
        // FakeModel.text reports 10 in / 5 out; a demo receipt reads better with realistic numbers.
        return replace("\"prompt_tokens\":10,\"completion_tokens\":5", "\"prompt_tokens\":$input,\"completion_tokens\":$output")
    }

    /** A turn with several tool calls at once (FakeModel.toolCall makes one). */
    private fun toolCalls(vararg calls: Triple<String, String, String>): String {
        val list = JsonArray(
            calls.mapIndexed { i, (id, name, arguments) ->
                buildJsonObject {
                    put("index", i)
                    put("id", id)
                    put("type", "function")
                    put("function", buildJsonObject { put("name", name); put("arguments", arguments) })
                }
            },
        )
        return "data: {\"choices\":[{\"delta\":{\"tool_calls\":$list},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"
    }

    private fun args(vararg pairs: Pair<String, String>): String = JsonObject(pairs.associate { (k, v) -> k to JsonPrimitive(v) }).toString()

    private fun modelList(ids: List<String>): String = buildJsonObject {
        put("data", buildJsonArray { ids.forEach { id -> add(buildJsonObject { put("id", id); put("object", "model") }) } })
    }.toString()

    companion object {
        const val SHOT_DIR = "/data/local/tmp/locus-shots"
        private const val SETTLE_MS = 1_500L
        private const val HOUR = 3_600_000L
        private const val DAY = 24 * HOUR
        private const val ACTION_WORKSPACE = "dev.locus.action.WORKSPACE"
        private const val ACTION_INSIGHTS = "dev.locus.action.INSIGHTS"
        private const val PROJECT = "/workspace/shop-app"
        private const val BROWSER_URL = "https://docs.python.org/3/library/csv.html#csv.DictReader"

        fun asked(): Boolean = InstrumentationRegistry.getArguments().getString("storeScreenshots") == "true"

        val CLAUDE = ProviderConfig("demo-anthropic", "Anthropic", ApiFormat.OPENAI_CHAT, "https://llm.test/anthropic/v1", "claude-opus-5-5", requiresKey = false, contextWindow = 1_000_000)
        val OPENAI = ProviderConfig("demo-openai", "OpenAI", ApiFormat.OPENAI_CHAT, "https://llm.test/openai/v1", "gpt-6.1-sol", requiresKey = false, contextWindow = 400_000)
        val ON_PHONE = ProviderConfig("demo-phone", "On this phone", ApiFormat.ON_DEVICE, "", "gemma-4-e2b", requiresKey = false)

        val CLAUDE_MODELS = listOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5", "claude-opus-4-8", "claude-sonnet-4-6")
        val GPT_MODELS = listOf("gpt-6.1-sol", "gpt-6.2-sol", "gpt-6-astra", "gpt-5.6")

        val MODELS_IN_USE = listOf(CLAUDE to "claude-opus-5-5", OPENAI to "gpt-6.1-sol", CLAUDE to "claude-sonnet-5-5", ON_PHONE to "gemma-4-e2b", CLAUDE to "claude-haiku-5-5")

        val HISTORY = listOf(
            Triple("Weekly meal plan", "Plan five dinners for this week, vegetarian, under 30 minutes each", "Here's a plan for Monday to Friday, with one shopping list at the end."),
            Triple("Summarise the Q4 planning notes", "Summarise notes/q4-planning.md in five bullets", "Five points from the Q4 planning notes, most important first."),
            Triple("Fix the CSS grid on the landing page", "The cards overflow on small screens, fix site/style.css", "The grid used a fixed 320px column; it now wraps with minmax()."),
            Triple("Translate the welcome email", "Translate the welcome email into Spanish and Portuguese", "Both translations are below, with the subject lines first."),
            Triple("Running pace calculator", "Make me a small pace calculator for 5k and 10k", "A pace calculator is in site/pace.html; open it from Files."),
            Triple("Compare two phone plans", "Which of these two phone plans is cheaper for 8 GB a month?", "The second plan is cheaper by about 4 a month at 8 GB."),
            Triple("Birthday party checklist", "A checklist for a kids' birthday party for 12 guests", "A checklist by week, then the day itself."),
        )

        val TOOL_CALLS = listOf(
            "read_file" to """{"path":"notes/q4-planning.md"}""",
            "browser_open" to """{"url":"https://kotlinlang.org/docs/releases.html"}""",
            "write_file" to """{"path":"site/pace.html"}""",
            "run_command" to """{"command":"python3 expenses/summarize.py expenses/sample.csv"}""",
            "memory_save" to """{"topic":"diet"}""",
            "edit_file" to """{"path":"site/style.css"}""",
            "list_files" to """{"path":"expenses"}""",
        )

        const val SUMMARIZE_PY = """import csv
import sys
from collections import defaultdict


def summarize(path):
    totals = defaultdict(float)
    with open(path, newline="") as f:
        for row in csv.DictReader(f):
            month = row["date"][:7]
            totals[(month, row["category"])] += float(row["amount"])
    return totals


if __name__ == "__main__":
    for (month, category), total in sorted(summarize(sys.argv[1]).items()):
        print(f"{month}  {category:<10} {total:>8.2f}")
"""

        const val SAMPLE_CSV = """date,category,amount
2026-11-02,groceries,64.20
2026-11-03,transport,18.00
2026-11-09,groceries,81.75
2026-11-14,eating out,42.50
2026-12-01,groceries,58.10
2026-12-05,transport,22.40
"""

        const val CHAT_CODE_REPLY = """Done. `summarize.py` reads the CSV and adds up each category per month:

```python
def summarize(path):
    totals = defaultdict(float)
    with open(path, newline="") as f:
        for row in csv.DictReader(f):
            month = row["date"][:7]
            totals[(month, row["category"])] += float(row["amount"])
    return totals
```

Run it on the sample with `python3 summarize.py sample.csv`. It expects `date`, `category` and `amount` columns; tell me if yours are named differently."""

        const val PHONE_SPECS = """# Two phones

| | Phone A | Phone B |
|---|---|---|
| Battery | 5,000 mAh | 4,600 mAh |
| Charging | 45 W | 65 W |
| Main camera | 50 MP, 1/1.3" | 50 MP, 1/1.56" |
| Weight | 196 g | 187 g |
"""

        const val HELPER_BATTERY = "Phone A lasts longer: 5,000 mAh against 4,600 mAh. Phone B charges faster (65 W, about 35 minutes to full)."
        const val HELPER_CAMERA = "Phone A's larger 1/1.3\" sensor takes cleaner low-light photos; Phone B is close in daylight."

        const val BROWSER_REPLY = """From the Python docs for `csv.DictReader`:

- **Short rows:** missing values are filled with `restval`, which is `None` unless you set it.
- **Long rows:** extra values go into a list under the `restkey` key.
- **Header:** without `fieldnames`, the first row names the columns.

So a row like `2026-12-05,transport` gives `amount = None`; pass `restval="0"` to treat it as zero."""

        const val LANDLORD_REPLY = """Here's a draft you can send:

Hi Maria,

The heating in the flat hasn't worked since Monday, and the radiators stay cold even with the boiler on. Could you arrange for someone to look at it this week? I'm home after 5 pm on weekdays, or I can leave a key with the neighbour.

Thanks for your help.

Kind regards,
Alex"""

        const val LOGIN_VM_BEFORE = """class LoginViewModel(private val auth: AuthRepository) : ViewModel() {
    fun login(email: String, password: String) {
        viewModelScope.launch(Dispatchers.Default) {
            _state.value = auth.login(email, password)
        }
    }
}
"""

        const val LOGIN_VM_AFTER = """class LoginViewModel(
    private val auth: AuthRepository,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    fun login(email: String, password: String) {
        viewModelScope.launch(dispatcher) {
            _state.value = auth.login(email, password)
        }
    }
}
"""

        const val TEST_BEFORE = """    private val viewModel = LoginViewModel(FakeAuth())
"""

        const val TEST_AFTER = """    private val dispatcher = StandardTestDispatcher()
    private val viewModel = LoginViewModel(FakeAuth(), dispatcher)
"""
    }
}
