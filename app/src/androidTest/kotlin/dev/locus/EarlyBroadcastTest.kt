package dev.locus

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.locus.core.data.device.ReminderReceiver
import dev.locus.testing.LocusTestRunner
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A broadcast that reaches the test process before any Hilt graph exists doesn't end it (#862). Not a
 * LocusTest on purpose: without HiltAndroidRule the process is as it is while the tests are being listed.
 */
@RunWith(AndroidJUnit4::class)
class EarlyBroadcastTest {
    @Test
    fun aBroadcastBeforeTheGraphIsDropped() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val before = LocusTestRunner.droppedBroadcasts.get()
        val handled = CountDownLatch(1)
        // Ordered, so the result receiver runs once ReminderReceiver is done with it.
        context.sendOrderedBroadcast(
            Intent(context, ReminderReceiver::class.java).setAction("dev.locus.test.EARLY"),
            null,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = handled.countDown()
            },
            null, 0, null, null,
        )
        assertTrue("the broadcast wasn't handled", handled.await(30, TimeUnit.SECONDS))
        // At least this one: the system may send its own meanwhile, which is the case this guards against.
        assertTrue("the broadcast wasn't dropped", LocusTestRunner.droppedBroadcasts.get() > before)
    }
}
