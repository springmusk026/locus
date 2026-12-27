package dev.locus.core.data.tasks

import android.app.Application
import dev.locus.core.data.tasks.random.Action
import dev.locus.core.data.tasks.random.RandomActions
import dev.locus.core.data.tasks.random.RandomModel
import dev.locus.core.data.tasks.random.RandomPhone
import dev.locus.core.data.tasks.random.RandomRules
import dev.locus.core.data.tasks.random.Reached
import dev.locus.core.data.tasks.random.What
import dev.locus.core.testing.SeededRule
import dev.locus.core.testing.SeededRun
import dev.locus.core.testing.shorterLists
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.random.Random
import kotlin.test.assertEquals

/**
 * Tasks, Needs you, run-chat retention, locked chats and restarts, in random order (#877): most bugs between them came from
 * two that each worked alone. After every action the rules hold ([RandomRules]); docs/TESTING.md, "Random actions", has them
 * with the page each comes from.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class RandomActionsTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun `whatever happens in whatever order, the rules hold`() {
        val run = SeededRun.of(System.getenv())
        val reached = mutableSetOf<Reached>()
        SeededRule(cases = CASES, shorter = ::shorterLists, show = { it.joinToString(" ") }, run = run) { r -> r.actions() }.holds { problem(it, reached) }
        // One seed alone, as a failure is run again, reaches only some.
        if (run.only == null) assertEquals(emptyList(), Reached.entries - reached, "the lists never get to these, so their rules can't fail")
    }

    /**
     * Two tasks first, so most of the actions have something to work on; runs come up more often than the rest. Now and then
     * actions that belong together ([TOGETHER]), which would hardly ever meet by themselves.
     */
    private fun Random.actions(): List<Action> = List(2) { action(What.CREATE) } + List(nextInt(5, LONGEST)) {
        when (nextInt(8)) {
            0, 1 -> TOGETHER.random(this).map { (what, how) -> Action(what, Action.NEWEST, how ?: nextInt(NUMBERS)) }
            in 2..4 -> listOf(action(RUNS.random(this)))
            else -> listOf(action(What.entries.random(this)))
        }
    }.flatten()

    private fun Random.action(what: What) = Action(what, nextInt(NUMBERS), nextInt(NUMBERS))

    private fun problem(actions: List<Action>, reached: MutableSet<Reached>): String? {
        var problem: String? = null
        val model = RandomModel()
        runTest {
            val phone = RandomPhone(this, context)
            try {
                val life = RandomActions(phone, model)
                val rules = RandomRules(phone, model, context)
                phone.app.start {}
                for ((at, action) in actions.withIndex()) {
                    problem = (life.take(action) ?: rules.broken())?.let { "after action ${at + 1}, $action: $it" }
                    if (problem != null) break
                }
            } finally {
                phone.close()
            }
        }
        reached += model.reached
        return problem
    }

    private companion object {
        const val CASES = 20
        const val LONGEST = 25
        const val NUMBERS = 60
        val RUNS = listOf(What.RUN, What.RUN, What.START, What.FINISH, What.RUN_NOW)

        // Kinds of an action (its `how`): what a run is answered with, and how far the clock moves.
        const val NEWS = 0
        const val NEW_FILE = 5
        const val EIGHT_DAYS = 3
        const val A_MONTH = 4

        /** Each for the newest task, chat or proposal. */
        val TOGETHER: List<List<Pair<What, Int?>>> = listOf(
            listOf(What.START to null, What.RESTART to null),
            listOf(What.START to null, What.WRITE to null, What.FINISH to null),
            listOf(What.START to null, What.DELETE_CHAT to null),
            listOf(What.START to null, What.LOCK to null, What.FINISH to NEWS),
            listOf(What.RUN to NEWS, What.LOCK to null),
            listOf(What.RUN to NEW_FILE, What.LOCK to null),
            listOf(What.RUN to NEW_FILE, What.CLOCK to EIGHT_DAYS, What.DISMISS to null),
            listOf(What.RUN to NEW_FILE, What.CLOCK to A_MONTH, What.RESTART to null),
            listOf(What.NEW_CHAT to null, What.ASK to null, What.LOCK to null, What.UNLOCK to null),
            listOf(What.NEW_CHAT to null, What.LOCK to null, What.ASK to null),
            listOf(What.NEW_CHAT to null, What.ASK to null, What.CLOCK to EIGHT_DAYS),
        )
    }
}
