package dev.locus

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.database.ExternalAgentChatEntity
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import javax.inject.Inject
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Locus itself, started in the last chat: the start window ([FirstScreen]) stays through the gate that looks the chat up
 * (`UnifiedChatRoute`) until what was said in it is there, for a Locus chat and a coding agent's.
 */
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = HiltTestApplication::class)
class StartInChatTest {
    @get:Rule
    val hilt = HiltAndroidRule(this)

    @Inject lateinit var settings: SettingsRepository
    @Inject lateinit var conversations: ConversationRepository
    @Inject lateinit var lastChat: LastChat
    @Inject lateinit var appLock: AppLock

    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun inject() {
        app.applicationInfo.nativeLibraryDir = File(app.cacheDir, "native").apply { mkdirs() }.path
        hilt.inject()
        appLock.start()
    }

    /** A chat holding [SAID], the last one open, with setup done. */
    private fun lastChat(prepare: suspend (id: String) -> Unit) = runBlocking {
        settings.setOnboardingDone(true)
        settings.setAppearance { it.copy(startInLastChat = true) }
        val id = conversations.create(null).id
        prepare(id)
        lastChat.opened(id)
        assertEquals(id, lastChat.toStartIn())
    }

    /** What's on screen when the start window lets go. */
    private fun firstFrame(): List<String> {
        val icon = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(ComponentName(app, MainActivity::class.java))
        val controller = Robolectric.buildActivity(MainActivity::class.java, icon).setup()
        try {
            val activity = controller.get()
            val content = activity.findViewById<View>(android.R.id.content)
            // A millisecond of the phone's clock at a time, so the chat is read long before the hold's own limit.
            var frames = 0
            while (content.viewTreeObserver.dispatchOnPreDraw()) {
                assertTrue(++frames < FirstScreen.LIMIT_MS - 100, "the chat never said it's there")
                runBlocking { delay(REAL_LOOK_MS) }
                shadowOf(app.mainLooper).idleFor(Duration.ofMillis(1))
            }
            return texts(activity.window.decorView)
        } finally {
            controller.close()
        }
    }

    private fun texts(view: View): List<String> = when (view) {
        is ViewRootForTest -> texts(view.semanticsOwner.unmergedRootSemanticsNode)
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun texts(node: SemanticsNode): List<String> =
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap(::texts)

    @Test
    fun `the start window stays until a Locus chat's messages are there`() {
        lastChat { id -> conversations.appendUserMessage(id, SAID) }
        val shown = firstFrame()
        assertTrue(shown.any { SAID in it }, "$shown")
    }

    @Test
    fun `the start window stays until a coding agent's chat is there`() {
        lastChat { id ->
            val said = ExternalTranscript(items = listOf(ExternalItem.User("u1", SAID, 1L)), next = 1).encode()
            assertEquals(ConversationRepository.Adoption.ADOPTED, conversations.adoptForAgent(id) { ExternalAgentChatEntity(id, "codex-acp", null, "", null, said, 1L, 1L) })
        }
        val shown = firstFrame()
        assertTrue(shown.any { SAID in it }, "$shown")
    }

    private companion object {
        const val SAID = "Where does the river start?"
        const val REAL_LOOK_MS = 20L
    }
}
