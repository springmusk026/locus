package dev.locus.feature.chat

import android.content.ClipData
import android.content.ClipDescription
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.ForeignContent
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Keeps the box's [TextFieldState] and the caller's text in step. The box reports each change ([typed]);
 * the caller's text comes back a moment later, possibly after more typing, so a value the box reported is
 * an echo, not text set from outside. Anything else the caller sets (a picked prompt, dictation, the box
 * emptied after Send) replaces the box's text ([external]).
 */
internal class ComposerTextSync {
    private val echoes = ArrayDeque<String>()

    /** What the box and the caller last agreed on, or the box last reported. */
    private var last: String? = null

    /** The box now holds [now] while the caller has [caller]: true when the caller should be told. */
    fun typed(now: String, caller: String): Boolean {
        val told = now == caller || (now == last && now in echoes)
        if (told) last = now else report(now)
        return !told
    }

    /** The caller is being told [now], by [typed] or by whoever put it in the box (dictation). */
    fun report(now: String) {
        last = now
        echoes.addLast(now)
        while (echoes.size > MAX_ECHOES) echoes.removeFirst()
    }

    /** The caller's text is [now], set from outside, and the box hasn't taken it yet. */
    fun waiting(now: String, box: String): Boolean = last != null && now != last && now != box && now !in echoes

    /** The caller's text is [text] while the box holds [box]: true when it was set from outside and the box should take it. */
    fun external(text: String, box: String): Boolean {
        val at = if (text == box) -1 else echoes.indexOf(text)
        // An echo of what was typed: it and everything reported before it are settled.
        if (at >= 0) repeat(at + 1) { echoes.removeFirst() } else echoes.clear()
        if (at < 0) last = text
        return text != box && at < 0
    }

    private companion object {
        /** A caller never lags more than a few keystrokes; older values are dropped. */
        const val MAX_ECHOES = 32
    }
}

/** The composer's text box state, kept in step with [text] both ways ([ComposerTextSync]). */
@Composable
internal fun rememberComposerTextState(text: String, sync: ComposerTextSync = remember { ComposerTextSync() }, onTextChange: (String) -> Unit): TextFieldState {
    val state = androidx.compose.foundation.text.input.rememberTextFieldState(text)
    val caller by rememberUpdatedState(text)
    val change by rememberUpdatedState(onTextChange)
    LaunchedEffect(state) {
        // A box Android restored as it was, while its caller has more by now (words added to the draft): the caller's counts.
        if (state.text.toString() != caller) state.setTextAndPlaceCursorAtEnd(caller)
        snapshotFlow { state.text.toString() }.collect { now -> if (sync.typed(now, caller)) change(now) }
    }
    LaunchedEffect(text) {
        if (sync.external(text, state.text.toString())) state.setTextAndPlaceCursorAtEnd(text)
    }
    return state
}

/** What Locus does with one item of a paste, a keyboard's image or a drop. */
internal enum class PasteItem {
    /** A picture: attached like one from the photo picker. */
    Attach,

    /** Text (or a link to text): left for the box to paste as text. */
    Text,

    /** A file that isn't a picture: not attached, and not pasted as its `content://` address either. */
    Refuse,
}

/**
 * How an item with [uri] and [text] is handled, its type being [mime] (the content provider's answer, else
 * the clip's). Pictures are attached; text stays text; any other file is refused, since the box would
 * otherwise show its address. A GIF counts as a picture: it is attached as the file it is.
 *
 * Locus reads what it attaches with its own permissions, so the same rule as Share applies ([ForeignContent]):
 * only `content://` from another app's provider. A `file://` address or one on Locus's own provider
 * ([ownPackage]) would copy Locus's private files into the workspace (#540); it is refused, and its text is
 * pasted only when the item carries text of its own (the box would otherwise read the address's content).
 */
internal fun pasteItemKind(uri: Uri?, text: CharSequence?, mime: String?, ownPackage: String): PasteItem = when {
    uri == null -> PasteItem.Text
    ForeignContent.refusal(uri.scheme, uri.authority, ownPackage) != null -> if (text.isNullOrEmpty()) PasteItem.Refuse else PasteItem.Text
    mime != null && ClipDescription.compareMimeTypes(mime, "image/*") -> PasteItem.Attach
    !text.isNullOrEmpty() -> PasteItem.Text
    mime != null && ClipDescription.compareMimeTypes(mime, "text/*") -> PasteItem.Text
    else -> PasteItem.Refuse
}

/**
 * The type of [item]: what its content provider says, else the one image type the clip [description] names
 * (a keyboard's sticker says `image/png` there), else its first type.
 */
internal fun pastedMime(item: ClipData.Item, description: ClipDescription?, providerType: (Uri) -> String?): String? {
    val uri = item.uri ?: return null
    val types = description?.let { d -> (0 until d.mimeTypeCount).map(d::getMimeType) }.orEmpty()
    return runCatching { providerType(uri) }.getOrNull()
        ?: types.firstOrNull { ClipDescription.compareMimeTypes(it, "image/*") }
        ?: types.firstOrNull()
}

/**
 * Receives pictures pasted into the composer, inserted from the keyboard (GIFs, stickers, screenshots
 * from its clipboard) or dropped on it (developer.android.com/develop/ui/compose/touch-input/copy-and-paste,
 * "Paste a rich content"). Pictures go to [onAttach], the same path as the photo picker: copied into
 * `inbox/`, downscaled, a chip above the box. Text pastes into the box as before. Other files are
 * refused with a message rather than pasted as their address.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun rememberComposerPaste(onAttach: (List<Uri>) -> Unit, canAttach: Boolean): ReceiveContentListener {
    val resolver = LocalContext.current.contentResolver
    val ownPackage = LocalContext.current.packageName
    val resources = LocalResources.current
    val feedback = Locus.feedback
    val attach by rememberUpdatedState(onAttach)
    val allowed by rememberUpdatedState(canAttach)
    return remember(resolver, resources, feedback, ownPackage) {
        ReceiveContentListener { content ->
            val description = content.clipMetadata.clipDescription
            val pictures = ArrayList<Uri>()
            var refused = 0
            val rest = content.consume { item ->
                val kind = pasteItemKind(item.uri, item.text, pastedMime(item, description, resolver::getType), ownPackage)
                if (kind == PasteItem.Attach) pictures += item.uri
                if (kind == PasteItem.Refuse) refused++
                kind != PasteItem.Text
            }
            when {
                // While Locus works the + sheet is off too: pictures wait for the next message.
                pictures.isNotEmpty() && !allowed -> feedback.show(resources.getString(R.string.chat_composer_paste_busy), Tone.Caution)
                pictures.isNotEmpty() -> attach(pictures)
            }
            if (refused > 0) feedback.show(resources.getQuantityString(R.plurals.chat_composer_paste_refused, refused, refused), Tone.Caution)
            rest
        }
    }
}

/**
 * Attaching files from the + sheet, the camera or a paste: [importing] counts the ones still being copied
 * in (one spinner chip, above the box), and a file that couldn't be read is reported once it's known. [cancel] drops them.
 */
@Stable
internal class ComposerAttach(private val launch: (List<Uri>) -> Unit, importingState: State<Int>, val cancel: () -> Unit) : (List<Uri>) -> Unit {
    val importing: Int by importingState

    override fun invoke(uris: List<Uri>) {
        if (uris.isNotEmpty()) launch(uris)
    }
}

/**
 * The files a screen's composer is having copied in, and how many of them failed and weren't reported yet. Kept
 * with the screen's other view models, since the copying goes on there through a rotation.
 */
internal class ComposerImports : ViewModel() {
    private val _importing = MutableStateFlow(0)
    val importing: StateFlow<Int> = _importing.asStateFlow()

    private val _failed = MutableStateFlow(0)
    val failed: StateFlow<Int> = _failed.asStateFlow()

    private class Batch(val count: Int, val copying: Deferred<Int>, val onDone: () -> Unit)

    private val batches: MutableSet<Batch> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** [copying] brings in [count] files and answers how many failed; [onDone] runs when all are in, or once it's cancelled. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun track(count: Int, copying: Deferred<Int>, onDone: () -> Unit) {
        val batch = Batch(count, copying, onDone)
        batches += batch
        _importing.update { it + count }
        copying.invokeOnCompletion { stopped ->
            if (!batches.remove(batch)) return@invokeOnCompletion
            val failed = if (stopped == null) copying.getCompleted() else null
            if (failed == 0) onDone()
            _failed.update { it + (failed ?: 0) }
            _importing.update { it - count }
        }
    }

    /** Drops the files still being copied in. Not waited for: a read of a file in the cloud may never return. */
    fun cancel() = batches.toList().filter { batches.remove(it) }.forEach { batch ->
        _importing.update { it - batch.count }
        batch.copying.cancel()
        batch.onDone()
    }

    fun failedShown() {
        _failed.value = 0
    }
}

/** [ComposerAttach] over [onAttach], which copies the files in and answers how many failed. */
@Composable
internal fun rememberComposerAttach(onAttach: (List<Uri>) -> Deferred<Int>): ComposerAttach {
    val context = LocalContext.current.applicationContext
    val resources = LocalResources.current
    val feedback = Locus.feedback
    val attach by rememberUpdatedState(onAttach)
    // Previews have no screen to keep it with.
    val imports = if (LocalViewModelStoreOwner.current != null) viewModel { ComposerImports() } else remember { ComposerImports() }
    val failed by imports.failed.collectAsState()
    LaunchedEffect(failed) {
        if (failed > 0) {
            imports.failedShown()
            feedback.show(resources.getQuantityString(R.plurals.chat_composer_attach_failed, failed, failed), Tone.Critical)
        }
    }
    val importing = imports.importing.collectAsState()
    return remember(imports, context) {
        // The camera's own file has served its turn once its copy is in the workspace.
        ComposerAttach({ uris -> imports.track(uris.size, attach(uris)) { CameraCapture.discard(context, uris) } }, importing, cancel = imports::cancel)
    }
}

/**
 * Copies each of [uris] in with [import], skipping the ones that fail; answers what was attached and how
 * many failed (a file that can't be read, a picture whose permission the keyboard took back). Cancelled, the ones already in
 * are given to [discard]: they were picked together, and the user never got any.
 */
internal suspend fun <T> importEach(uris: List<Uri>, discard: suspend (T) -> Unit = {}, import: suspend (Uri) -> T): Pair<List<T>, Int> {
    var failed = 0
    val done = mutableListOf<T>()
    for (uri in uris) {
        try {
            done += import(uri)
        } catch (e: kotlinx.coroutines.CancellationException) {
            done.forEach { discard(it) }
            throw e
        } catch (_: Exception) {
            failed++
        }
    }
    return done to failed
}
