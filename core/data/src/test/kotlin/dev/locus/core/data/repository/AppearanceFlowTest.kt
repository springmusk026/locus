package dev.locus.core.data.repository

import dev.locus.core.model.AppSettings
import dev.locus.core.model.AppearanceSettings
import dev.locus.core.model.ThemeMode
import dev.locus.core.model.TranscriptTextSize
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** [SettingsRepository.appearance]: the theme every activity draws in, held for the process. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppearanceFlowTest {

    private val dark = AppearanceSettings(ThemeMode.DARK, pureBlack = true, transcriptText = TranscriptTextSize.LARGE)

    @Test
    fun holdsTheStoredAppearanceOnceRead() = runTest {
        val graph = TestGraph(backgroundScope, AppSettings(appearance = dark), dispatcher = StandardTestDispatcher(testScheduler))
        val appearance = graph.settingsRepository.appearance
        assertNull(appearance.value, "nothing is known before the store's first read")
        runCurrent()
        assertEquals(dark, appearance.value)
        // The same flow for every activity, so a recreated one starts from what's already read.
        assertSame(appearance, graph.settingsRepository.appearance)
    }

    @Test
    fun followsChanges() = runTest {
        val graph = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
        val appearance = graph.settingsRepository.appearance
        runCurrent()
        assertEquals(AppearanceSettings(), appearance.value)
        graph.settingsRepository.setAppearance { it.copy(theme = ThemeMode.LIGHT) }
        runCurrent()
        assertEquals(AppearanceSettings(theme = ThemeMode.LIGHT), appearance.value)
    }

    @Test
    fun aStoreThatCantBeReadGivesTheDefaults() = runTest {
        val failing = flow<AppSettings> { throw IOException("disk went away") }
        assertEquals(listOf(AppearanceSettings()), appearanceOf(failing).toList())
    }

    @Test
    fun aReadErrorAfterAValueKeepsItAndThenGivesTheDefaults() = runTest {
        val settings = flow {
            emit(AppSettings(appearance = dark))
            emit(AppSettings(appearance = dark, customInstructions = "unrelated"))
            throw IOException("disk went away")
        }
        // Changes elsewhere in the settings don't emit again.
        assertEquals(listOf(dark, AppearanceSettings()), appearanceOf(settings).toList())
    }
}
