package dev.locus.core.markdown

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.yield
import org.junit.Test
import kotlin.test.assertEquals

/** The picture caches go when the last screen stops, not on TRIM_MEMORY_UI_HIDDEN (#658). */
class ScreenReleaseTest {
    private class Counts {
        var hidden = 0
        var shown = 0
        val hook = ScreenHook(onHidden = { hidden++ }, onShown = { shown++ })
    }

    @Test fun `the last stop releases, once, and a start says the screens are back`() {
        val c = Counts()
        val screens = ScreenHooks(visibleAtStart = false).apply { add(c.hook) }
        screens.started()
        screens.started() // a second activity on top
        screens.stopped(changingConfigurations = false)
        assertEquals(0, c.hidden, "one is still started")
        screens.stopped(changingConfigurations = false)
        assertEquals(1, c.hidden)
        screens.stopped(changingConfigurations = false)
        assertEquals(1, c.hidden, "never below zero, never twice")
        screens.started()
        assertEquals(2, c.shown, "the first start and the return")
    }

    @Test fun `rotation releases nothing`() {
        val c = Counts()
        val screens = ScreenHooks(visibleAtStart = false).apply { add(c.hook) }
        screens.started()
        screens.stopped(changingConfigurations = true)
        screens.started()
        assertEquals(0, c.hidden)
        screens.stopped(changingConfigurations = false)
        assertEquals(1, c.hidden)
    }

    @Test fun `watching began while a screen was up, its stop still releases`() {
        val c = Counts()
        val screens = ScreenHooks(visibleAtStart = true).apply { add(c.hook) }
        screens.stopped(changingConfigurations = false)
        assertEquals(1, c.hidden)
    }

    @Test fun `every hook is called`() {
        val a = Counts()
        val b = Counts()
        val screens = ScreenHooks(visibleAtStart = true).apply { add(a.hook); add(b.hook) }
        screens.stopped(changingConfigurations = false)
        assertEquals(1 to 1, a.hidden to b.hidden)
    }

    @Test fun `the WebView teardown waits for a render in progress, then runs`() = runBlocking {
        val mutex = Mutex()
        val release = LockedRelease(this, mutex)
        var torn = 0
        mutex.lock() // a render holds it
        release.request { torn++ }
        yield()
        assertEquals(0, torn, "not while the render runs")
        mutex.unlock()
        yield()
        assertEquals(1, torn, "right after it ends, so the WebView isn't left alive")
    }

    @Test fun `a screen coming back cancels a teardown still waiting`() = runBlocking {
        val mutex = Mutex()
        val release = LockedRelease(this, mutex)
        var torn = 0
        mutex.lock()
        release.request { torn++ }
        yield()
        release.cancel()
        mutex.unlock()
        yield()
        assertEquals(0, torn)
    }
}
