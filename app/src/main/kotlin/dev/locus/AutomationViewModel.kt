package dev.locus

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.automation.AccessDecision
import dev.locus.core.data.automation.AppSigner
import dev.locus.core.data.automation.AutomationAccess
import dev.locus.core.data.automation.AutomationBridge
import dev.locus.core.data.automation.AutomationContract
import dev.locus.core.data.automation.AutomationRequest
import dev.locus.core.data.automation.AutomationResult
import dev.locus.core.data.automation.AutomationStart
import dev.locus.core.data.automation.Caller
import dev.locus.core.data.automation.Parsed
import dev.locus.core.data.repository.SettingsRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** The request is dealt with and its activity closes, first opening [openChat] when the caller asked for that. */
internal data class AutomationEnd(val openChat: String? = null)

/**
 * One request from another app ([AutomationActivity]), from its intent to its answer. Kept through a rotation, so the
 * sheet stays. The caller always hears back once: when the sheet is left without an answer, the request ends as refused
 * ([onCleared]). Only the process dying leaves it without one.
 */
@HiltViewModel
internal class AutomationViewModel @Inject constructor(
    @param:ApplicationContext private val app: Context,
    private val bridge: AutomationBridge,
    private val settings: SettingsRepository,
) : ViewModel() {
    private val callers = AutomationCallers(app, settings)

    var prompt by mutableStateOf<AutomationPrompt?>(null)
        private set

    private val _end = MutableStateFlow<AutomationEnd?>(null)
    val end: StateFlow<AutomationEnd?> = _end

    /** [receive] has the request: false in a new activity, and in one Android rebuilt after the process died. */
    val received: Boolean get() = reply != null

    /** The request was allowed and is starting: leaving the screen no longer ends it. */
    var starting = false
        private set

    private var reply: AutomationReply? = null
    private var requestId: String? = null

    /** Reads [intent], once: after a rotation it's the same request. The caller is what Android says about it. */
    fun receive(intent: Intent, callingPackage: String?, launchedFrom: String?) {
        if (received) return
        val result = runCatching { IntentCompat.getParcelableExtra(intent, AutomationContract.EXTRA_RESULT_INTENT, PendingIntent::class.java) }.getOrNull()
        // The PendingIntent's creator only decides where the result goes, never who is asking.
        val pkg = AutomationAccess.identify(callingPackage, launchedFrom)
        val to = AutomationReply(
            pendingIntent = result.takeIf { AutomationAccess.resultTarget(pkg, result?.creatorPackage) },
            // A broadcast goes only to a package Android named as the caller of this activity.
            broadcastTo = (callingPackage ?: launchedFrom).takeIf { result == null },
        )
        reply = to
        val extras = intent.extras
        val parsed = AutomationRequest.parse(intent.action, extras?.keySet().orEmpty()) { key ->
            @Suppress("DEPRECATION")
            runCatching { extras?.get(key) }.getOrNull()
        }
        when (parsed) {
            is Parsed.Invalid -> refuse(parsed.reason)
            is Parsed.Ok -> {
                requestId = parsed.request.requestId
                viewModelScope.launch { decide(parsed.request, callers.of(pkg), to.goesOut) }
            }
        }
    }

    private suspend fun decide(request: AutomationRequest, caller: Caller, goesOut: Boolean) {
        when (val decision = callers.decide(caller)) {
            AccessDecision.Run -> run(request, caller)
            AccessDecision.Confirm -> prompt = AutomationPrompt(request, caller, off = false, answerGoesOut = goesOut)
            AccessDecision.Off -> prompt = AutomationPrompt(request, caller, off = true, answerGoesOut = goesOut)
            is AccessDecision.Refuse -> refuse(decision.reason)
        }
    }

    fun turnOn() {
        viewModelScope.launch {
            settings.setAutomationEnabled(true)
            prompt = prompt?.copy(off = false)
        }
    }

    fun decline() {
        prompt = null
        refuse("The user didn't allow it.")
    }

    fun runOnce() = allow {}

    fun alwaysAllow() = allow { pkg -> settings.setAutomationCaller(pkg, true, AppSigner.of(app.packageManager, pkg)?.current) }

    fun never() {
        val pkg = prompt?.caller?.packageName ?: return
        prompt = null
        viewModelScope.launch {
            settings.setAutomationCaller(pkg, false)
            refuse("The user chose never to allow this app.")
        }
    }

    private fun allow(remember: suspend (String) -> Unit) {
        val p = prompt ?: return
        prompt = null
        starting = true
        viewModelScope.launch {
            withContext(NonCancellable) {
                p.caller.packageName?.let { remember(it) }
                run(p.request, p.caller)
            }
        }
    }

    /** Starts [request]. Not cut short by the activity ending meanwhile, so the caller learns how it went. */
    private suspend fun run(request: AutomationRequest, caller: Caller) = withContext(NonCancellable) {
        starting = true
        val to = reply
        when (val started = bridge.start(request, caller) { result -> to?.send(app, result) }) {
            is AutomationStart.Failed -> refuse(started.reason)
            is AutomationStart.Started -> _end.value = AutomationEnd(started.chatId.takeIf { (request as? AutomationRequest.StartChat)?.openChat == true })
        }
    }

    private fun refuse(reason: String) {
        if (_end.value != null) return
        reply?.send(app, AutomationResult(AutomationContract.Status.REFUSED, error = reason, requestId = requestId))
        _end.value = AutomationEnd()
    }

    /** The activity is gone for good. A request being started answers for itself; any other one still open is refused. */
    override fun onCleared() {
        if (!starting) refuse("The request was closed before it was answered.")
    }
}
