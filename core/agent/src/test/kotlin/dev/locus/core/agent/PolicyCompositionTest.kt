package dev.locus.core.agent

import dev.locus.core.model.ToolPolicy
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every combination of the layers that decide a call, through a real [AgentLoop] (`authorizeAndRun`:
 * the run's limits, the user's policy and read-only, taint, a loaded skill's manifest, the workflow's
 * scope, the tool's own confirmation, then the reviewer and the user). Each call ends one of three ways,
 * ordered RUN < ASK < DENY ([CallOutcome]), and the layers only ever add up:
 *
 * - switching any one layer on (or the policy one step stricter) never lowers the outcome, whatever the
 *   others are; the reviewer is held fixed for this, since letting an asking call run is its job;
 * - Deny and every refusal (a Read-only chat for a call that changes something, the project's limits)
 *   win over everything else;
 * - a helper's run, held to its parent's scope with [RunScope.and] through [AgentConfig.inherited], ends
 *   exactly as one run with both scopes' limits as its own would, so never looser than either alone.
 *
 * Both [Probe]s are checked: one that changes something, where read-only refuses outright, and an
 * observation, where read-only refuses only what would ask. Each table is run once and shared, and the
 * properties are checked over it, so a failure names the combination. See [PolicyHarness].
 */
class PolicyCompositionTest {
    @Test
    fun `each layer bites on its own`() = runTest {
        val base = Layers()
        val send = mapOf(
            base to CallOutcome.RUN,
            base.copy(policy = ToolPolicy.ASK) to CallOutcome.ASK,
            base.copy(policy = ToolPolicy.DENY) to CallOutcome.DENY,
            base.copy(readOnlyMode = true) to CallOutcome.DENY,
            base.copy(project = true) to CallOutcome.DENY,
            base.copy(workflow = true) to CallOutcome.ASK,
            base.copy(skill = true) to CallOutcome.ASK,
            base.copy(taint = true) to CallOutcome.ASK,
            base.copy(confirm = true) to CallOutcome.ASK,
            base.copy(readOnlyRun = true) to CallOutcome.DENY,
            base.copy(reviewer = ReviewerSays.RUN) to CallOutcome.RUN,
            // An allowed call isn't blocked on the reviewer's word alone: it comes to the user; one set to Ask is blocked.
            base.copy(reviewer = ReviewerSays.BLOCK) to CallOutcome.ASK,
            base.copy(policy = ToolPolicy.ASK, reviewer = ReviewerSays.BLOCK) to CallOutcome.DENY,
            // The reviewer's yes runs a call that would have asked.
            base.copy(policy = ToolPolicy.ASK, reviewer = ReviewerSays.RUN) to CallOutcome.RUN,
        )
        for ((layers, outcome) in send) assertEquals(outcome, PolicyHarness.outcome(Probe.SEND, layers), "${Probe.SEND} $layers")
    }

    @Test
    fun `an observation runs read-only, unless something would make it ask`() = runTest {
        val base = Layers()
        val ro = base.copy(readOnlyRun = true)
        val fetch = mapOf(
            base to CallOutcome.RUN,
            base.copy(readOnlyMode = true) to CallOutcome.RUN,
            ro to CallOutcome.RUN,
            base.copy(taint = true) to CallOutcome.ASK,
            base.copy(skill = true) to CallOutcome.ASK,
            base.copy(workflow = true) to CallOutcome.ASK,
            base.copy(confirm = true) to CallOutcome.ASK,
            // The reviewer doesn't look at an allowed observation.
            base.copy(reviewer = ReviewerSays.BLOCK) to CallOutcome.RUN,
            // Read-only: what would ask is refused, by cantAsk (taint, skill, workflow) or before asking (confirm, Ask).
            ro.copy(taint = true) to CallOutcome.DENY,
            ro.copy(skill = true) to CallOutcome.DENY,
            ro.copy(workflow = true) to CallOutcome.DENY,
            ro.copy(confirm = true) to CallOutcome.DENY,
            ro.copy(policy = ToolPolicy.ASK) to CallOutcome.DENY,
            base.copy(project = true) to CallOutcome.DENY,
        )
        for ((layers, outcome) in fetch) assertEquals(outcome, PolicyHarness.outcome(Probe.FETCH, layers), "${Probe.FETCH} $layers")
    }

    @Test
    fun `switching a layer on never makes a call less restricted`() = runTest {
        val failures = Probe.entries.flatMap { probe ->
            val outcomes = table(probe)
            outcomes.flatMap { (layers, outcome) ->
                layers.stricter().mapNotNull { (what, stricter) ->
                    val after = outcomes.getValue(stricter)
                    "$probe $layers: $outcome, with $what on: $after".takeIf { after < outcome }
                }
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun `a blocking reviewer is the strictest reviewer`() = runTest {
        val failures = Probe.entries.flatMap { probe ->
            val outcomes = table(probe)
            outcomes.filterKeys { it.reviewer == ReviewerSays.BLOCK }.flatMap { (layers, blocked) ->
                listOf(ReviewerSays.OFF, ReviewerSays.RUN).mapNotNull { other ->
                    val looser = outcomes.getValue(layers.copy(reviewer = other))
                    "$probe $layers: $blocked, with reviewer $other: $looser".takeIf { blocked < looser }
                }
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun `deny and every refusal win whatever the other layers are`() = runTest {
        val failures = Probe.entries.flatMap { probe ->
            // A Read-only chat refuses only calls that change something; it lets an observation through.
            table(probe).filter { (l, outcome) ->
                (l.policy == ToolPolicy.DENY || l.project || (l.readOnlyMode && !probe.observation)) && outcome != CallOutcome.DENY
            }.map { (l, o) -> "$probe $l: $o" }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun `a helper held to its parent's scope ends as one run with both scopes would`() = runTest {
        val none = ScopeBits.NONE
        for (probe in Probe.entries) assertEquals(CallOutcome.RUN, PolicyHarness.outcome(probe, ToolPolicy.ALLOW, none, none), "$probe, empty scopes")
        // Read-only from the parent and taint from the child: neither alone refuses the observation, together they do.
        val parent = none.copy(readOnly = true)
        assertEquals(CallOutcome.DENY, PolicyHarness.outcome(Probe.FETCH, ToolPolicy.ALLOW, none.copy(taint = true), parent))

        val scopes = ScopeBits.all()
        val failures = mutableListOf<String>()
        for (probe in Probe.entries) for (policy in listOf(ToolPolicy.ALLOW, ToolPolicy.ASK)) {
            val alone = scopes.associateWith { PolicyHarness.outcome(probe, policy, it, parent = null) }
            for (child in scopes) for (p in scopes) {
                val held = PolicyHarness.outcome(probe, policy, child, p)
                val floor = maxOf(alone.getValue(child), alone.getValue(p))
                // Every limit here is an OR for a call that changes something, so the two scopes add up to the stricter one.
                val expected = if (probe.observation) alone.getValue(child or p) else floor
                if (held != expected || held < floor) failures += "$probe $policy, child $child, parent $p: $held, expected $expected (alone ${alone.getValue(child)} and ${alone.getValue(p)})"
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    private companion object {
        private val lock = Mutex()
        private val tables = mutableMapOf<Probe, Map<Layers, CallOutcome>>()

        /** Every combination's outcome for [probe], run once for the whole class. */
        suspend fun table(probe: Probe): Map<Layers, CallOutcome> = lock.withLock {
            tables.getOrPut(probe) { Layers.all().associateWith { PolicyHarness.outcome(probe, it) } }
        }
    }
}
