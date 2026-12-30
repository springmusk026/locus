package dev.locus.feature.tasks

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import java.time.ZoneId

/**
 * The clock the list is worded by, read again when [spoken] says that words change, when the screen comes back, and when the
 * phone's time, time zone or 12/24-hour setting does; nothing runs while the screen isn't visible. [shown] is what's on the
 * list: anything new there is worded by the time it came.
 */
@Composable
internal fun rememberRunClock(shown: Any, millis: () -> Long, spoken: (now: Long) -> SpokenTimes): RunClock {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var reading by remember { mutableIntStateOf(0) }
    val clock = remember(shown, reading) { RunClock(millis(), ZoneId.systemDefault(), DateFormat.is24HourFormat(context)) }
    LifecycleStartEffect(context) {
        val changed = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                reading++
            }
        }
        // Android sends ACTION_TIME_CHANGED for the 12/24-hour setting too.
        val changes = IntentFilter(Intent.ACTION_TIME_CHANGED).apply { addAction(Intent.ACTION_TIMEZONE_CHANGED) }
        ContextCompat.registerReceiver(context, changed, changes, ContextCompat.RECEIVER_NOT_EXPORTED)
        reading++
        onStopOrDispose { context.unregisterReceiver(changed) }
    }
    val change = spoken(clock.now).nextChange(clock)
    LaunchedEffect(owner, clock, reading, change) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            delay(change - clock.now)
            reading++
        }
    }
    return clock
}
