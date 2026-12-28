package dev.locus.feature.library

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.repository.LibraryRepository
import dev.locus.core.database.ProjectDao
import dev.locus.core.database.ProjectEntity
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** Library when reading it fails: the shared error state, with Try again reading it once more (#720). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class LibraryFailedUiTest {

    @get:Rule val main = MainDispatcherRule()

    @get:Rule val compose = createEmptyComposeRule()

    private val scope = CoroutineScope(SupervisorJob())
    private var scenario: ActivityScenario<ComponentActivity>? = null

    @After
    fun tearDown() {
        scenario?.close()
        scope.cancel()
    }

    @Test
    fun `a failed read shows the error state and Try again reads the library again`() {
        val g = TestGraph(scope)
        val reads = AtomicInteger()
        val broken = object : ProjectDao by g.database.projectDao {
            override fun observeAll(): Flow<List<ProjectEntity>> = flow {
                reads.incrementAndGet()
                throw IOException("database disk image is malformed")
            }
        }
        val vm = main.own(
            LibraryViewModel(
                LibraryRepository(
                    g.home, g.secrets, g.mcp, g.mcpSignIn, g.linux, g.httpClient, g.secretResolver, g.context, g.io,
                    g.database.conversationDao, broken, g.keyOrigins, scope,
                ),
            ),
        )
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { LibraryRoute(onBack = {}, viewModel = vm) } }
        }
        val title = context.getString(R.string.library_load_failed_title)
        // The library is read on another thread, which waitForIdle doesn't wait for.
        compose.waitUntil(WAIT_MILLIS) { compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }

        // ErrorState: the title is a heading and the message is announced; EmptyState was neither.
        compose.onNodeWithText(title)
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).assertExists()
        compose.onNodeWithText("database disk image is malformed").assertExists()

        val before = reads.get()
        compose.onNodeWithText(context.getString(dev.locus.core.designsystem.R.string.common_try_again)).performClick()
        compose.waitUntil(WAIT_MILLIS) { reads.get() > before }
        compose.waitForIdle()
        assertEquals(before + 1, reads.get(), "Try again reads the library once more")
    }

    private companion object {
        const val WAIT_MILLIS = 10_000L
    }
}
