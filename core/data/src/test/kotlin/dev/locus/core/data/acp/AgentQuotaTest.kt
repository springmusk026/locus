package dev.locus.core.data.acp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Plan quota (docs/design/external-agents.md, "Plan quota"): each vendor's answer as it was seen on the phone
 * (2026-12-08, account ids redacted), malformed and changed answers, and the refresh policy.
 */
class AgentQuotaTest {
    private val now = 1_796_700_000_000L

    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    // ---- Claude: _claude/rateLimit on usage_update ----

    @Test
    fun `claude's rate limit on a usage_update is a plan window`() {
        val update = AcpUpdate.parse(
            obj(
                """{"sessionUpdate":"usage_update","used":53000,"size":200000,"_meta":{"_claude/rateLimit":
                {"status":"allowed_warning","resetsAt":1796746433,"rateLimitType":"seven_day","utilization":0.82,"isUsingOverage":false}}}""",
            ),
        )
        val usage = assertIs<AcpUpdate.Usage>(update)
        assertEquals(53_000, usage.usage.used)
        val w = assertNotNull(usage.planLimit)
        assertEquals(QuotaWindow.Kind.WEEKLY, w.kind)
        assertEquals(0.82, w.used!!, 1e-9)
        assertEquals(1_796_746_433_000L, w.resetsAt)
        assertTrue(w.warning)
        assertFalse(w.limited)
    }

    @Test
    fun `claude's windows - five hour, per model, rejected, percentages, and unknown types`() {
        val five = QuotaParsers.claudeRateLimit(obj("""{"_claude/rateLimit":{"status":"allowed","rateLimitType":"five_hour","utilization":12}}"""))!!
        assertEquals(QuotaWindow.Kind.FIVE_HOUR, five.kind)
        assertEquals(0.12, five.used!!, 1e-9) // a percentage is read as one
        val opus = QuotaParsers.claudeRateLimit(obj("""{"_claude/rateLimit":{"status":"rejected","rateLimitType":"seven_day_opus","resetsAt":1796746433}}"""))!!
        assertEquals("Opus", opus.scope)
        assertNull(opus.used)
        assertTrue(opus.limited)
        assertEquals(1.0, opus.usedShare)
        assertNull(QuotaParsers.claudeRateLimit(obj("""{"_claude/rateLimit":{"status":"allowed","rateLimitType":"overage"}}""")))
        assertNull(QuotaParsers.claudeRateLimit(obj("""{"other":1}""")))
        assertNull(QuotaParsers.claudeRateLimit(obj("""{"_claude/rateLimit":"nope"}""")))
        assertNull(QuotaParsers.claudeRateLimit(null))
    }

    @Test
    fun `a usage_update with only a rate limit is a plan limit, and without either it's nothing new`() {
        val only = AcpUpdate.parse(obj("""{"sessionUpdate":"usage_update","_meta":{"_claude/rateLimit":{"status":"allowed","rateLimitType":"five_hour","utilization":0.3}}}"""))
        assertEquals(QuotaWindow.Kind.FIVE_HOUR, assertIs<AcpUpdate.PlanLimit>(only).window.kind)
        assertIs<AcpUpdate.Other>(AcpUpdate.parse(obj("""{"sessionUpdate":"usage_update"}""")))
        // A plain one keeps working as before.
        assertNull(assertIs<AcpUpdate.Usage>(AcpUpdate.parse(obj("""{"sessionUpdate":"usage_update","used":1,"size":2}"""))).planLimit)
    }

    // ---- Codex ----

    private val codexOutput = """
        {"id":1,"result":{"userAgent":"codex/0.172.0"}}
        {"id":2,"result":{"ordinaryUsageAllowed":true,"rateLimits":{"limitId":"codex","primary":{"usedPercent":0,"windowDurationMins":300,"resetsAt":1796746433},"secondary":{"usedPercent":0,"windowDurationMins":10080,"resetsAt":1797217438},"credits":{"hasCredits":false,"unlimited":false,"balance":"0"},"individualLimit":null,"spendControlReached":false,"planType":"plus","rateLimitReachedType":null},"rateLimitsByLimitId":{"codex":{"limitId":"codex","primary":{"usedPercent":0,"windowDurationMins":300,"resetsAt":1796746433},"secondary":{"usedPercent":0,"windowDurationMins":10080,"resetsAt":1797217438},"credits":{"hasCredits":false,"unlimited":false,"balance":"0"},"planType":"plus"}},"rateLimitResetCredits":{"availableCount":0,"credits":[]},"accountId":"acct-redacted","rateLimitUpsell":null}}
    """.trimIndent()

    @Test
    fun `codex app-server's rate limits - 5-hour and weekly, the plan, no account id`() {
        val (result, error) = QuotaParsers.codexAnswer(codexOutput, 2)!!
        assertNull(error)
        val q = QuotaParsers.codexRateLimits(result, now)!!
        assertEquals("Plus", q.plan)
        assertEquals(listOf(QuotaWindow.Kind.FIVE_HOUR, QuotaWindow.Kind.WEEKLY), q.windows.map { it.kind })
        assertEquals(1_796_746_433_000L, q.windows[0].resetsAt)
        assertEquals(0.0, q.windows[0].used!!, 1e-9)
        assertNull(q.windows[0].scope) // "codex" is the main limit
        assertFalse(q.toString().contains("acct"))
        assertEquals(AgentQuota.Source.CODEX_APP_SERVER, q.source)
    }

    @Test
    fun `codex per-model limits, other window lengths, credits and errors`() {
        val result = obj(
            """{"rateLimitsByLimitId":{"codex":{"primary":{"usedPercent":40,"windowDurationMins":300,"resetsAt":1796746433},"planType":"pro"},
            "gpt-6-codex":{"primary":{"usedPercent":90,"windowDurationMins":1440,"resetsAt":1796750000},"credits":{"hasCredits":true,"unlimited":false,"balance":"12.50"}}}}""",
        )
        val q = QuotaParsers.codexRateLimits(result, now)!!
        val model = q.windows.first { it.scope == "gpt-6-codex" && it.kind == QuotaWindow.Kind.WINDOW }
        assertEquals(1440, model.minutes)
        assertEquals("12.50", q.windows.first { it.kind == QuotaWindow.Kind.CREDITS }.balance)
        assertEquals(model, q.tightest(now))
        // An error, and answers that aren't rate limits.
        assertEquals("Not logged in", QuotaParsers.codexAnswer("""{"id":2,"error":{"code":-32600,"message":"Not logged in"}}""", 2)!!.second)
        assertNull(QuotaParsers.codexAnswer("not json\n{\"id\":1,\"result\":{}}", 2))
        assertNull(QuotaParsers.codexRateLimits(obj("""{"rateLimits":{"primary":{"windowDurationMins":300}}}"""), now))
        assertNull(QuotaParsers.codexRateLimits(obj("""{"something":"else"}"""), now))
    }

    @Test
    fun `codex session file's last token_count is read with its time`() {
        val output = """
            @@mtime 1796690000
            {"timestamp":"2026-12-08T04:49:12.000Z","type":"event_msg","payload":{"type":"token_count","info":null,"rate_limits":{"primary":{"used_percent":23.0,"window_minutes":300,"resets_at":1796746433},"secondary":{"used_percent":61.0,"window_minutes":10080,"resets_at":1797217438},"credits":{"has_credits":false,"unlimited":false,"balance":null},"plan_type":"plus"}}}
        """.trimIndent()
        val q = QuotaParsers.codexSessionFile(output)!!
        assertEquals(Instant.parse("2026-12-08T04:49:12Z").toEpochMilli(), q.asOf)
        assertEquals(AgentQuota.Source.CODEX_SESSION_FILE, q.source)
        assertEquals(0.61, q.tightest(q.asOf)!!.used!!, 1e-9)
        assertNull(QuotaParsers.codexSessionFile("@@mtime 1\n{\"payload\":{\"type\":\"agent_message\"}}"))
        assertNull(QuotaParsers.codexSessionFile(""))
    }

    // ---- Copilot ----

    private fun frame(body: String) = "Content-Length: ${body.toByteArray().size}\r\n\r\n$body"

    @Test
    fun `copilot's quota - premium requests shown, unlimited ones hidden`() {
        val output = frame(
            """{"jsonrpc":"2.0","id":1,"result":{"quotaSnapshots":{"chat":{"isUnlimitedEntitlement":true,"remainingPercentage":100,"tokenBasedBilling":true},
            "completions":{"isUnlimitedEntitlement":true},"premium_interactions":{"isUnlimitedEntitlement":false,"entitlementRequests":200,"usedRequests":1,
            "overage":0,"remainingPercentage":99.7,"resetDate":"2027-01-01T00:00:00.000Z","hasQuota":true,"tokenBasedBilling":true,"overageEntitlement":0}}}}""",
        )
        val (result, error) = QuotaParsers.copilotAnswer(output, 1)!!
        assertNull(error)
        val q = QuotaParsers.copilotQuota(result, now)!!
        val w = q.windows.single()
        assertEquals(QuotaWindow.Kind.PREMIUM_REQUESTS, w.kind)
        assertEquals(0.003, w.used!!, 1e-6)
        assertEquals(1.0, w.usedAmount)
        assertEquals(200.0, w.limitAmount)
        assertEquals(Instant.parse("2027-01-01T00:00:00Z").toEpochMilli(), w.resetsAt)
    }

    @Test
    fun `copilot offline, all unlimited, and garbage`() {
        val offline = frame("""{"jsonrpc":"2.0","id":1,"error":{"code":-32603,"message":"Not authenticated. Please authenticate first."}}""")
        val (_, message) = QuotaParsers.copilotAnswer(offline, 1)!!
        assertTrue(QuotaParsers.copilotNotAuthenticated(message))
        val unlimited = QuotaParsers.copilotQuota(obj("""{"quotaSnapshots":{"chat":{"isUnlimitedEntitlement":true}}}"""), now)!!
        assertTrue(unlimited.windows.single().unlimited)
        assertNull(QuotaParsers.copilotQuota(obj("""{"quotaSnapshots":{}}"""), now))
        assertNull(QuotaParsers.copilotAnswer("Content-Length: 5\r\n\r\nhello", 1))
        assertNull(QuotaParsers.copilotAnswer(frame("""{"jsonrpc":"2.0","id":7,"result":{}}"""), 1))
    }

    // ---- Kiro ----

    private val kiroText = "Estimated Usage | resets on 2027-01-01 | KIRO FREE\n" +
        "Bonus credits\n" +
        "Kiro first-upgrade welcome credits: 0.00/0 credits used, expires in 357 days\n" +
        "Credits (0.36 of 50 covered in plan), 0.7%\n" +
        "Manage your plan at https://app.kiro.dev/account/usage\n"

    @Test
    fun `kiro's usage text - monthly credits, reset, plan`() {
        val q = QuotaParsers.kiroUsage(kiroText, now)!!
        assertEquals("Kiro Free", q.plan)
        val w = q.windows.single() // a 0/0 bonus isn't shown
        assertEquals(QuotaWindow.Kind.MONTHLY, w.kind)
        assertEquals(0.007, w.used!!, 1e-9)
        assertEquals(0.36, w.usedAmount)
        assertEquals(50.0, w.limitAmount)
        // A plain date is the user's calendar day: local midnight, so it never shows a day early west of UTC.
        assertEquals(java.time.LocalDate.parse("2027-01-01").atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(), w.resetsAt)
    }

    @Test
    fun `kiro's stream-json, with colours and bonus credits`() {
        val text = "\u001B[1mEstimated Usage\u001B[0m | resets on 2027-01-01 | KIRO PRO\nWelcome credits: 20.00/100 credits used, expires in 12 days\nCredits (900 of 1000 covered in plan), 90%\n"
        val stream = """{"type":"metadata","data":{"contextUsagePercentage":3.6}}""" + "\n" +
            Json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), kotlinx.serialization.json.buildJsonObject {
                put("type", kotlinx.serialization.json.JsonPrimitive("runFinished"))
                put("data", kotlinx.serialization.json.buildJsonObject { put("finalText", kotlinx.serialization.json.JsonPrimitive(text)) })
            })
        val q = QuotaParsers.kiroUsage(stream, now)!!
        assertEquals("Kiro Pro", q.plan)
        assertEquals(0.9, q.tightest(now)!!.used!!, 1e-9)
        val bonus = q.windows.first { it.kind == QuotaWindow.Kind.CREDITS }
        assertEquals("Welcome credits", bonus.scope)
        assertEquals(0.2, bonus.used!!, 1e-9)
    }

    @Test
    fun `kiro's older layout is read, an unknown one isn't`() {
        val old = QuotaParsers.kiroUsage("Credits used\n████░░ 42% (resets on 01/31)\n", now)!!
        assertEquals(0.42, old.windows.single().used!!, 1e-9)
        assertNotNull(old.windows.single().resetsAt)
        assertNull(QuotaParsers.kiroUsage("Usage: lots\nSomething new | 3 things\n", now))
        assertNull(QuotaParsers.kiroUsage("", now))
    }

    @Test
    fun `kiro's metering - number, object, list`() {
        assertEquals(0.12, QuotaParsers.kiroMetering(obj("""{"sessionId":"s","meteringUsage":0.12}"""))!!, 1e-9)
        assertEquals(0.5, QuotaParsers.kiroMetering(obj("""{"meteringUsage":[{"unit":"credit","unitPlural":"credits","value":0.2},{"unit":"credit","value":0.3}]}"""))!!, 1e-9)
        assertEquals(0.1, QuotaParsers.kiroMetering(obj("""{"meteringUsage":{"value":0.1}}"""))!!, 1e-9)
        assertNull(QuotaParsers.kiroMetering(obj("""{"meteringUsage":[{"unit":"token","value":5}]}""")))
        assertNull(QuotaParsers.kiroMetering(obj("""{"contextUsagePercentage":3.6}""")))
    }

    // ---- The model ----

    @Test
    fun `tightest window - most used still current, expired ones skipped`() {
        val q = AgentQuota(
            listOf(
                QuotaWindow(QuotaWindow.Kind.FIVE_HOUR, used = 0.95, resetsAt = now - 1),
                QuotaWindow(QuotaWindow.Kind.WEEKLY, used = 0.4, resetsAt = now + 10),
                QuotaWindow(QuotaWindow.Kind.CREDITS, unlimited = true),
            ),
            asOf = now, source = AgentQuota.Source.CODEX_APP_SERVER,
        )
        assertEquals(QuotaWindow.Kind.WEEKLY, q.tightest(now)!!.kind)
        assertEquals(QuotaWindow.Kind.FIVE_HOUR, q.tightest(now - 10)!!.kind)
    }

    @Test
    fun `names that look like emails or ids are dropped`() {
        assertNull(QuotaParsers.cleanName("sam@example.com"))
        assertNull(QuotaParsers.cleanName("4f3c2a1b9e8d7c6b5a4f3e2d"))
        assertEquals("plus", QuotaParsers.cleanName(" plus "))
        val q = QuotaParsers.codexRateLimits(obj("""{"rateLimits":{"limitId":"sam@example.com","primary":{"usedPercent":5,"windowDurationMins":300},"planType":"a@b.c"}}"""), now)!!
        assertNull(q.plan)
        assertNull(q.windows.single().scope)
    }

    @Test
    fun `the store keeps readings across restarts`() {
        val file = java.io.File.createTempFile("quota", ".json").apply { deleteOnExit() }
        val q = AgentQuota(listOf(QuotaWindow(QuotaWindow.Kind.WEEKLY, used = 0.5)), "Plus", now, AgentQuota.Source.CODEX_APP_SERVER)
        QuotaStore(file).save(mapOf("codex-acp" to q))
        assertEquals(mapOf("codex-acp" to q), QuotaStore(file).load())
        file.writeText("{broken")
        assertEquals(emptyMap(), QuotaStore(file).load())
    }

    // ---- The policy ----

    private class FakeRunner(var exchangeOutput: String = "", var runOutput: QuotaRun = QuotaRun(1, "")) : QuotaRunner {
        val exchanges = AtomicInteger()
        val runs = AtomicInteger()
        val commands = java.util.Collections.synchronizedList(mutableListOf<String>())
        val running = AtomicInteger()
        val most = AtomicInteger()

        override suspend fun run(command: String, timeoutMs: Long): QuotaRun {
            commands += command
            runs.incrementAndGet()
            return runOutput
        }

        override suspend fun exchange(command: String, input: String, timeoutMs: Long, done: (String) -> Boolean): String {
            commands += command
            exchanges.incrementAndGet()
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            delay(20)
            running.decrementAndGet()
            return exchangeOutput
        }
    }

    private val codex = AgentCatalog.find("codex-acp", emptyList())!!
    private val copilot = AgentCatalog.find("github-copilot-cli", emptyList())!!
    private val kiro = AgentCatalog.find("kiro", emptyList())!!

    private fun quotas(runner: QuotaRunner, scope: CoroutineScope, clock: () -> Long) = AgentQuotas(runner, QuotaStore(null), scope, clock)

    private suspend fun AgentQuotas.settled(id: String) = withTimeout(5_000) {
        while (states.value[id]?.checking != false) delay(5)
        states.value.getValue(id)
    }

    @Test
    fun `codex is read at most every 5 minutes unless the user refreshes`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var t = now
        val runner = FakeRunner(codexOutput)
        val quotas = quotas(runner, scope) { t }
        quotas.refresh(codex)
        val first = quotas.settled("codex-acp")
        assertEquals("Plus", first.quota?.plan)
        assertNull(first.problem)
        t += 4 * 60_000
        quotas.refresh(codex)
        quotas.afterTurn(codex)
        advanceUntilIdle() // everything scheduled has run, so "nothing happened" is a fact
        assertEquals(1, runner.exchanges.get())
        quotas.refresh(codex, force = true)
        quotas.settled("codex-acp")
        assertEquals(2, runner.exchanges.get())
        t += 5 * 60_000
        quotas.afterTurn(codex)
        quotas.settled("codex-acp")
        assertEquals(3, runner.exchanges.get())
        // The command is the bundled binary's app-server under a time limit; nothing else ran.
        assertTrue(runner.commands.all { "timeout 30" in it && "app-server" in it })
        scope.cancel()
    }

    @Test
    fun `checks run one at a time, and copilot and kiro wait 15 minutes`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var t = now
        val runner = FakeRunner(codexOutput, QuotaRun(0, kiroText))
        val quotas = quotas(runner, scope) { t }
        quotas.refreshAll(listOf(codex, copilot, codex, kiro))
        quotas.settled("codex-acp")
        quotas.settled("github-copilot-cli")
        quotas.settled("kiro")
        assertEquals(1, runner.most.get())
        assertEquals(2, runner.exchanges.get()) // codex once, copilot once
        assertEquals("Kiro Free", quotas.states.value["kiro"]?.quota?.plan)
        assertEquals(QuotaProblem.FAILED, quotas.states.value["github-copilot-cli"]?.problem) // it answered nothing Locus knows
        t += 14 * 60_000
        quotas.refreshAll(listOf(copilot, kiro))
        advanceUntilIdle() // everything scheduled has run, so "nothing happened" is a fact
        assertEquals(1, runner.runs.get())
        t += 60_000
        quotas.refresh(kiro)
        quotas.settled("kiro")
        assertEquals(2, runner.runs.get())
        scope.cancel()
    }

    @Test
    fun `a failed check keeps the last reading and says why`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var t = now
        val runner = FakeRunner(codexOutput)
        val quotas = quotas(runner, scope) { t }
        quotas.refresh(codex)
        val good = quotas.settled("codex-acp").quota!!
        t += 6 * 60_000
        // Offline: the server's error, and no session file either.
        runner.exchangeOutput = """{"id":2,"error":{"message":"error sending request for url (https://chatgpt.com/backend-api/wham/usage)"}}"""
        quotas.refresh(codex)
        val after = quotas.settled("codex-acp")
        assertEquals(good, after.quota)
        assertEquals(QuotaProblem.OFFLINE, after.problem)
        assertEquals(1, runner.runs.get()) // the session file was tried
        scope.cancel()
    }

    @Test
    fun `codex signed out isn't read from its session file, copilot offline isn't signed out`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val runner = FakeRunner("""{"id":2,"error":{"message":"Not logged in. Run codex login."}}""")
        val quotas = quotas(runner, scope) { now }
        quotas.refresh(codex)
        assertEquals(QuotaProblem.SIGNED_OUT, quotas.settled("codex-acp").problem)
        assertEquals(0, runner.runs.get())
        runner.exchangeOutput = frame("""{"jsonrpc":"2.0","id":1,"error":{"message":"Not authenticated. Please authenticate first."}}""")
        quotas.refresh(copilot)
        assertEquals(QuotaProblem.OFFLINE, quotas.settled("github-copilot-cli").problem)
        scope.cancel()
    }

    @Test
    fun `kiro that times out or prints something new is unavailable, never zero`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var t = now
        val runner = FakeRunner(runOutput = QuotaRun(null, ""))
        val quotas = quotas(runner, scope) { t }
        quotas.refresh(kiro)
        assertEquals(QuotaProblem.TIMED_OUT, quotas.settled("kiro").problem)
        runner.runOutput = QuotaRun(0, "Your usage: see the website")
        quotas.refresh(kiro, force = true)
        val s = quotas.settled("kiro")
        assertEquals(QuotaProblem.UNREADABLE, s.problem)
        assertNull(s.quota)
        assertTrue(runner.commands.all { it.startsWith("export KIRO_KAS_NODE_PATH=") && "</dev/null" in it })
        scope.cancel()
    }

    @Test
    fun `claude's windows come after turns and add up, other agents aren't probed`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var t = now
        val runner = FakeRunner()
        val quotas = quotas(runner, scope) { t }
        quotas.onSignal("claude-acp", "chat1", QuotaSignal.Window(QuotaWindow(QuotaWindow.Kind.FIVE_HOUR, used = 0.2)))
        t += 1_000
        quotas.onSignal("claude-acp", "chat1", QuotaSignal.Window(QuotaWindow(QuotaWindow.Kind.WEEKLY, used = 0.1)))
        quotas.onSignal("claude-acp", "chat1", QuotaSignal.Window(QuotaWindow(QuotaWindow.Kind.FIVE_HOUR, used = 0.3)))
        val q = quotas.states.value.getValue("claude-acp").quota!!
        assertEquals(listOf(0.1, 0.3), q.windows.map { it.used })
        assertEquals(t, q.asOf)
        quotas.onSignal("kiro", "chat2", QuotaSignal.Credits(0.25))
        quotas.onSignal("kiro", "chat2", QuotaSignal.Credits(0.5))
        assertEquals(0.75, quotas.chatCredits.value.getValue("chat2"), 1e-9)
        for (id in listOf("claude-acp", "antigravity-acp", "opencode", "custom-1")) {
            quotas.refresh(AgentCatalog.find(id, emptyList()) ?: ExternalAgentSpec.custom(dev.locus.core.model.CustomAgent(id, "X", "x acp")), force = true)
        }
        advanceUntilIdle() // everything scheduled has run, so "nothing happened" is a fact
        assertEquals(0, runner.exchanges.get() + runner.runs.get())
        assertEquals(QuotaSupport.TERMINAL, AgentQuotas.support("antigravity-acp"))
        scope.cancel()
    }
}
