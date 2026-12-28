package dev.locus

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import dev.locus.core.agent.TextAction
import dev.locus.core.data.lock.AppLock
import dev.locus.core.designsystem.ProvideSecureWindow
import dev.locus.core.designsystem.SheetPages
import dev.locus.core.designsystem.toastFeedback
import dev.locus.core.ui.AppLockGate
import dev.locus.core.ui.TextActionCallbacks
import dev.locus.core.ui.TextActionSheet
import dev.locus.core.ui.TranslateLanguage
import javax.inject.Inject
import dev.locus.core.ui.R as UiR

/**
 * "Locus" in other apps' text-selection menu (ACTION_PROCESS_TEXT, docs/design/everyday-tools.md): a
 * sheet over the other app with Rewrite, Fix grammar, Shorter, Translate and Ask. The result goes back
 * into the field through setResult when the app allows it (not EXTRA_PROCESS_TEXT_READONLY), and can
 * always be copied or shared. The sheet shows only once Locus is unlocked when the app lock is on.
 *
 * Not noHistory: the result is set as the activity finishes, and the other app reads it then. Ask hands
 * the text to MainActivity, which makes it a new chat's draft as the old "Ask Locus" entry did.
 */
@AndroidEntryPoint
class ProcessTextActivity : ComponentActivity() {
    @Inject lateinit var appLock: AppLock

    @Inject lateinit var startTheme: StartTheme

    @Inject lateinit var settings: dev.locus.core.data.repository.SettingsRepository

    private val model: ProcessTextViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val selected = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
        val readOnly = intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false)
        if (!model.start(selected, readOnly, resources.configuration.locales[0])) {
            finish()
            return
        }
        val callbacks = Callbacks()
        val theme = startTheme.copy()
        setContent {
            AppTheme(settings.appearance, edgeToEdge = false, copy = theme) {
                ProvideSecureWindow(window) {
                    AppLockGate(appLock, onBack = ::finish) {
                        val ui by model.ui.collectAsStateWithLifecycle()
                        SheetPages(ui, page = { it.step.javaClass.name }) { TextActionSheet(it, callbacks) }
                    }
                }
            }
        }
    }

    private inner class Callbacks : TextActionCallbacks {
        override fun run(action: TextAction) = model.run(action)

        override fun pickLanguage() = model.pickLanguage()

        override fun chooseLanguage(language: TranslateLanguage) = model.chooseLanguage(language)

        override fun cancel() = model.cancel()

        override fun back() = model.back()

        override fun dismiss() = finish()

        override fun replace(text: String) {
            setResult(Activity.RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, text))
            finish()
        }

        override fun copy(text: String) {
            runCatching { getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Locus", text)) }
            // Android 13 and later confirm a copy themselves.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                val copied = getString(UiR.string.ui_text_action_copied)
                toastFeedback(this@ProcessTextActivity).show(copied) // toast: the sheet closes as it copies, so no snackbar would be seen
            }
            finish()
        }

        override fun share(text: String) {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            try {
                startActivity(Intent.createChooser(send, null))
            } catch (_: ActivityNotFoundException) {
                // No app takes text: the sheet stays, with Copy.
                return
            }
            finish()
        }

        override fun ask() {
            // The whole selection (ShareViewModel caps a draft itself), as "Ask Locus" used to send it.
            val selected = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
            startActivity(
                Intent(this@ProcessTextActivity, MainActivity::class.java)
                    .setAction(Intent.ACTION_PROCESS_TEXT)
                    .putExtra(Intent.EXTRA_PROCESS_TEXT, selected)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            finish()
        }

        override fun openSettings() {
            startActivity(Intent(this@ProcessTextActivity, MainActivity::class.java).setAction(LaunchActions.MODELS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
        }
    }
}
