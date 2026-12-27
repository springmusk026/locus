package dev.locus.core.data.tasks

import android.app.Application
import dev.locus.core.data.tasks.random.Action
import dev.locus.core.data.tasks.random.RandomActions
import dev.locus.core.data.tasks.random.RandomModel
import dev.locus.core.data.tasks.random.RandomPhone
import dev.locus.core.data.tasks.random.RandomRules
import dev.locus.core.data.tasks.random.What
import dev.locus.core.testing.SeededRule
import dev.locus.core.testing.shorterLists
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.random.Random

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
    fun `whatever happens in whatever order, the rules hold`() =
        SeededRule(cases = CASES, shorter = ::shorterLists, show = { it.joinToString(" ") }) { r -> r.actions() }.holds(::problem)

    /** Two tasks first, so most of the actions have something to work on; runs come up more often than the rest. */
    private fun Random.actions(): List<Action> =
        List(2) { action(What.CREATE) } + List(nextInt(5, LONGEST)) { action(if (nextBoolean()) RUNS.random(this) else What.entries.random(this)) }

    private fun Random.action(what: What) = Action(what, nextInt(NUMBERS), nextInt(NUMBERS))

    private fun problem(actions: List<Action>): String? {
        var problem: String? = null
        runTest {
            val phone = RandomPhone(this, context)
            try {
                val model = RandomModel()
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
        return problem
    }

    private companion object {
        const val CASES = 20
        const val LONGEST = 30
        const val NUMBERS = 60
        val RUNS = listOf(What.RUN, What.RUN, What.START, What.FINISH, What.RUN_NOW)
    }
}
