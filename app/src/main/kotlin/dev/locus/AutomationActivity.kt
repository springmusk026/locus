package dev.locus

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import dev.locus.core.data.agent.OpenChatLink
import dev.locus.core.data.repository.SettingsRepository
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Where other apps (Tasker, Automate, a script) ask Locus to start a chat, run a saved workflow or run
 * a scheduled task now (docs/design/android-bridge.md). It is exported without a manifest permission,
 * so apps that can't declare Locus's permission can still ask, but nothing runs without the user:
 * automation must be on in Settings, and each request is confirmed in a sheet unless Android names the
 * app and the user allowed it (once in Locus, or by granting it the RUN_TASK permission). The request
 * is parsed and checked before anything is shown ([AutomationViewModel]); what runs is tainted as input from that app.
 *
 * An activity, not a receiver or service: a task runs in Locus's foreground service, which Android only
 * lets Locus start while it is on screen, and the confirmation needs a screen anyway. Leaving it ends the request
 * ([onStop]). It isn't noHistory: such an activity never gets another's result (Android's `noHistory`), and before
 * Android 11 unlocking Locus can open the phone's own credential screen.
 */
@AndroidEntryPoint
class AutomationActivity : ComponentActivity() {
    @Inject lateinit var startTheme: StartTheme

    @Inject lateinit var settings: SettingsRepository

    @Inject lateinit var appLock: dev.locus.core.data.lock.AppLock

    private val model: AutomationViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The process died under the sheet: whether the request had started isn't known, so it isn't run again.
        if (savedInstanceState != null && !model.received) {
            finish()
            return
        }
        val launchedFrom = if (Build.VERSION.SDK_INT >= 34) runCatching { launchedFromPackage }.getOrNull() else null
        model.receive(intent, callingPackage, launchedFrom)
        // A request that needs the user is confirmed only after Locus is unlocked: the sheet can turn
        // automation on and remember an app. One that runs without asking shows nothing, so it keeps
        // working while Locus is locked (docs/design/app-lock.md).
        val theme = startTheme.copy()
        setContent {
            AppTheme(settings.appearance, edgeToEdge = false, copy = theme) {
                dev.locus.core.designsystem.ProvideSecureWindow(window) {
                    model.prompt?.let { p ->
                        dev.locus.core.ui.AppLockGate(appLock, onBack = model::decline) {
                            // design-exception: the activity finishes with the answer, and the sheet with it.
                            AutomationSheet(p, AutomationAnswers(model::turnOn, model::runOnce, model::alwaysAllow, model::never, model::decline))
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            model.end.filterNotNull().first().openChat?.let { chat ->
                startActivity(OpenChatLink.attach(this@AutomationActivity, Intent(this@AutomationActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), chat))
            }
            finish()
        }
    }

    /** Leaving the sheet ends the request; a rotation, the screen turning off and the phone's credential screen don't. */
    override fun onStop() {
        super.onStop()
        val unlocking = Build.VERSION.SDK_INT < Build.VERSION_CODES.R && appLock.expectingReturn
        val screenOff = getSystemService(PowerManager::class.java)?.isInteractive == false
        val comesBack = isChangingConfigurations || unlocking || screenOff
        if (!comesBack && !model.starting) finish()
    }
}
