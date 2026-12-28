package dev.locus

import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.device.PhoneRequest
import dev.locus.core.designsystem.SheetFor
import dev.locus.feature.settings.CalendarRationaleSheet
import dev.locus.feature.settings.PermissionBlockedSheet
import dev.locus.feature.settings.PhoneSystemPages

/**
 * Shows what the phone integration tools need from the screen (docs/design/android-bridge.md): the
 * calendar permission prompt, the contact picker and the Photo Picker. Requests arrive only while
 * Locus is in front ([dev.locus.core.data.device.PhoneRequests]); each is answered once.
 */
@Composable
internal fun PhoneRequestHost(vm: PhoneRequestsViewModel = hiltViewModel()) {
    val requests = vm.requests
    DisposableEffect(requests) {
        val detach = requests.attach()
        onDispose { detach() }
    }
    PhoneRequestScreen(requests.current.collectAsStateWithLifecycle().value, requests::answer)
}

/** [current]'s prompt, picker or sheet; [answer] gets what came of it. A rotation keeps the one that's showing. */
@Composable
internal fun PhoneRequestScreen(current: PhoneRequest?, answer: (id: Long, value: Any?) -> Unit) {
    PermissionsScreen(current as? PhoneRequest.Permissions, answer)
    val reply by rememberUpdatedState(answer)
    var asked by rememberSaveable { mutableLongStateOf(-1L) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> reply(asked, granted) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        reply(asked, result.data?.data.takeIf { result.resultCode == Activity.RESULT_OK })
    }
    val one = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> reply(asked, listOfNotNull(uri)) }
    val max = (current as? PhoneRequest.Photos)?.max?.coerceAtLeast(2) ?: 2
    val many = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(max)) { uris -> reply(asked, uris) }
    LaunchedEffect(current?.id) {
        val request = current?.takeIf { it.id != asked } ?: return@LaunchedEffect
        asked = request.id
        val media = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
        try {
            when (request) {
                is PhoneRequest.Permission -> permission.launch(request.permission)
                is PhoneRequest.Pick -> pick.launch(request.intent)
                is PhoneRequest.Photos -> if (request.max <= 1) one.launch(media) else many.launch(media)
                is PhoneRequest.Permissions -> Unit // PermissionsScreen
            }
        } catch (_: ActivityNotFoundException) {
            reply(request.id, null)
        }
    }
}

/** What shows for a [PhoneRequest.Permissions]: Locus's own sheet before or after Android's prompt, or [NONE] of them. */
private enum class PermissionSheet { NONE, RATIONALE, BLOCKED }

/**
 * Several permissions after Locus's own rationale (the calendar write tools, docs/design/phone-integrations.md), or how
 * to turn them on when Android won't ask again.
 */
@Composable
private fun PermissionsScreen(request: PhoneRequest.Permissions?, answer: (id: Long, value: Any?) -> Unit) {
    val activity = LocalActivity.current
    val context = LocalContext.current
    // The sheet, and the request it's for: one that ran out of time takes its sheet along.
    var asked by rememberSaveable { mutableLongStateOf(-1L) }
    var sheet by rememberSaveable { mutableStateOf(PermissionSheet.NONE) }
    val prompt = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val granted = result.isNotEmpty() && result.values.all { it }
        // Denied without Android's prompt showing (denied twice before): say how to turn it on, then answer.
        val blocked = !granted && request != null && activity != null &&
            request.permissions.none { ActivityCompat.shouldShowRequestPermissionRationale(activity, it) }
        if (blocked) sheet = PermissionSheet.BLOCKED else answer(asked, granted)
    }
    LaunchedEffect(request?.id) {
        if (request == null || request.id == asked) return@LaunchedEffect
        asked = request.id
        sheet = PermissionSheet.RATIONALE
    }
    SheetFor(request?.takeIf { it.id == asked && sheet != PermissionSheet.NONE }?.let { it to sheet }) { (request, open) ->
        val refuse = {
            sheet = PermissionSheet.NONE
            answer(request.id, false)
        }
        when (open) {
            PermissionSheet.NONE -> Unit
            PermissionSheet.RATIONALE -> CalendarRationaleSheet(
                title = request.rationale.title,
                message = request.rationale.message,
                onContinue = {
                    sheet = PermissionSheet.NONE
                    prompt.launch(request.permissions.toTypedArray())
                },
                onDismiss = refuse,
            )
            PermissionSheet.BLOCKED -> PermissionBlockedSheet(
                message = request.rationale.blockedHint,
                onAppInfo = {
                    refuse()
                    PhoneSystemPages.appInfo(context)
                },
                onDismiss = refuse,
            )
        }
    }
}
