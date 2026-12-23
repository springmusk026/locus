package dev.locus.feature.chat

/*
 * The chat StreamSteadyTest streams into: a few earlier messages, then a reply with headings, paragraphs, a list, a
 * table, and code blocks of the three sizes ChatCode.kt treats differently (under 1,500 characters, up to 4,000, and
 * over), each followed by more text.
 */

/** How the reply starts: its first text marks where the reply's row begins. */
internal const val FIRST_HEADING = "Why the checkout tests fail"

/** The header of every code card in the reply. */
internal const val CODE_LABEL = "Kotlin"

/** The card above the composer when a chat ends on the user's message with nothing running. */
internal const val NO_REPLY = "No reply to your last message."

/** Enough to fill the screen before the reply starts, so the list follows its end from the first frame. */
internal val EARLIER = listOf(
    ChatItem.User("u1", "The checkout suite keeps failing on the build box."),
    ChatItem.Assistant(
        "a1",
        "I'll look at the logs and the cart client first. The failures started after the session service moved to its " +
            "own process, and they come and go, which points at timing rather than at the tests' expectations.",
    ),
    ChatItem.User("u2", "Thanks. The coupon tests too, please."),
    ChatItem.Assistant(
        "a2",
        "They share the same cart setup, so yes, they're affected. Of the last forty runs on the build box, eleven failed, " +
            "always in a test that touches the cart in its first second, and never on a laptop.",
    ),
    ChatItem.User("u3", "Then explain what's going on, with the fix."),
)

private val FRUIT = listOf(
    "apples", "pears", "plums", "lemons", "limes", "figs", "dates", "melons", "grapes",
    "cherries", "peaches", "apricots", "kiwis", "mangoes", "papayas", "oranges", "quinces",
)

/**
 * A test class with a case for each of [count] fruit. No string or comment spans lines, so a finished line's colours
 * can't depend on what comes after it.
 */
private fun suite(count: Int) = "class CartClientTest {\n    private val gate = SessionGate(FakeAuth())\n" +
    "    private val client = CartClient(FakeServer(), gate)\n\n" +
    FRUIT.take(count).mapIndexed { i, fruit ->
        val name = "adds" + fruit.replaceFirstChar { it.uppercase() }
        "    @Test\n    fun $name() = runTest {\n        val cart = client.cart(gate.session())\n" +
            "        cart.add(Item(\"$fruit\", quantity = ${i + 2}))\n        val total = cart.total()\n" +
            "        assertEquals(${i + 2}, cart.items.single().quantity)\n        assertTrue(total > Money.ZERO, \"total for $fruit\")\n    }"
    }.joinToString("\n\n") + "\n}"

private val GATE_START = """
    |class SessionGate(private val auth: AuthClient) {
    |    private val ready = CompletableDeferred<Session>()
    |    private var started = false
    |
    |    fun start(scope: CoroutineScope) {
    |        check(!started) { "start the gate once" }
    |        started = true
    |        scope.launch {
    |            val session = auth.login(TestUsers.shopper)
    |            ready.complete(session)
    |        }
    |    }
    |
""".trimMargin()

private val GATE_END = """
    |    suspend fun session(): Session = withTimeout(TIMEOUT_MS) { ready.await() }
    |
    |    fun isReady(): Boolean = ready.isCompleted
    |
    |    private companion object {
    |        const val TIMEOUT_MS = 5_000L
    |    }
    |}
""".trimMargin()

private val PROSE = Segment(
    "prose",
    "## $FIRST_HEADING\n\n" +
        "The checkout tests fail because the cart service is called before the session is ready. On a fast laptop the session " +
        "usually wins that race, so the tests pass locally, but on the build box the cart call often goes first and gets an " +
        "empty session back, which the client then treats as a logged-out shopper.\n\n" +
        "There are three places where this shows up, and each one needs a slightly different change. The first is the test " +
        "setup itself, the second is the retry in the cart client, and the third is the way the fake server answers requests " +
        "that arrive before it has finished starting.\n\n",
    rests = true,
)

/** The short block, with a pause in the middle (so a code card's gap at rest is measured), ending with more text. */
private val SHORT_CODE = listOf(
    Segment("short code", "The gate is small. It holds the session until the login call has finished:\n\n```kotlin\n$GATE_START\n", rests = true),
    Segment(
        "short code end",
        "$GATE_END\n```\n\nWith the gate in place, every test asks it for the session before it touches the cart, so the order no longer " +
            "depends on how fast the machine is.\n\n",
        rests = true,
    ),
)

internal val SCRIPT = listOf(
    PROSE,
    Segment(
        "list",
        "### What changes\n\n" +
            "- Wait for the session before the first cart call, instead of hoping it is already there\n" +
            "- Give the cart client one retry with a short back-off when the session is missing\n" +
            "- Make the fake server answer in the same order as the real one does\n" +
            "- Keep the timeouts as they are, so a slow run still fails loudly\n\n",
        rests = true,
    ),
    Segment(
        "table",
        "Here is how each test behaves before and after the change, over fifty runs on the build box:\n\n" +
            "| Test | Before | After | Runs |\n|------|--------|-------|------|\n" +
            "| addsItem | flaky | passes | 50 |\n| removesItem | fails | passes | 50 |\n| appliesCoupon | flaky | passes | 50 |\n" +
            "| removesCoupon | fails | passes | 50 |\n| checksOut | fails | passes | 50 |\n| refundsOrder | flaky | passes | 50 |\n\n",
        rests = true,
    ),
) + SHORT_CODE + listOf(
    Segment(
        "mid code",
        "The cart client's tests then read like this, one per kind of item:\n\n```kotlin\n${suite(MID_CASES)}\n```\n\n" +
            "Each test now waits for the gate, and none of them sleeps, so the suite is as fast as before.\n\n",
        rests = true,
    ),
    Segment(
        "long code",
        "For the whole catalogue the same pattern repeats, which is long but plain:\n\n```kotlin\n${suite(LONG_CASES)}\n```\n\n" +
            "That's the whole change. Run the suite a few times on the build box to confirm it stays green.",
        rests = true,
    ),
)

/** A shorter reply, for the runs that only look at how a reply ends: still taller than the screen. */
internal val SHORT_SCRIPT = listOf(PROSE) + SHORT_CODE

private const val MID_CASES = 8
private const val LONG_CASES = 17
