package dev.locus.core.data.widget

import dev.locus.core.agent.SecretScrubber
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.needsyou.NeedsYou
import dev.locus.core.data.needsyou.NeedsYouFeed
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the Needs you widget shows, as it changes (docs/design/needs-you.md, "The widget"): Needs you's own feed
 * and the lock's settings, through [needsYouWidgetModel]. No polling of its own; it emits only when the widget
 * would differ.
 */
@Singleton
class NeedsYouWidgetFeed @Inject constructor(
    needsYou: NeedsYou,
    appLock: AppLock,
    secrets: SecretStore,
    @param:ApplicationScope scope: CoroutineScope,
) {
    val state: SharedFlow<NeedsYouWidgetModel> = needsYouWidgetStates(needsYou.feed, appLock.status.map { it?.settings }, secrets::valuesForScrubbing)
        .flowOn(Dispatchers.IO)
        .shareIn(scope, SharingStarted.WhileSubscribed(SHARE_STOP_MS, replayExpirationMillis = 0), replay = 1)

    private companion object {
        const val SHARE_STOP_MS = 5_000L
    }
}

/** After a failed read, how long the widget says so before the feed is read again. */
const val NEEDS_YOU_WIDGET_RETRY_MS = 30_000L

/**
 * The widget's states from [feed] and [lock] (null until the lock's settings are read). [NeedsYouWidgetModel.Loading]
 * first and until both are known; [NeedsYouWidgetModel.Failed] when reading fails, then read again after [retryMs].
 * Only the lock's settings matter, so the session locking and unlocking changes nothing here. The vault ([vault]) is
 * read for scrubbing only when there's a row whose title could show; when it can't be read the rows have no titles.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun needsYouWidgetStates(
    feed: Flow<NeedsYouFeed>,
    lock: Flow<AppLockSettings?>,
    vault: suspend () -> Collection<String>,
    retryMs: Long = NEEDS_YOU_WIDGET_RETRY_MS,
): Flow<NeedsYouWidgetModel> =
    combine(feed, lock.filterNotNull().distinctUntilChanged(), ::Pair)
        .mapLatest<Pair<NeedsYouFeed, AppLockSettings>, NeedsYouWidgetModel> { (f, l) ->
            val scrub = if (l.enabled || f.isEmpty) null else scrubber(vault)
            needsYouWidgetModel(f, l, scrub)
        }
        .retryWhen { cause, _ ->
            if (cause is CancellationException) return@retryWhen false
            emit(NeedsYouWidgetModel.Failed)
            delay(retryMs)
            true
        }
        .onStart { emit(NeedsYouWidgetModel.Loading) }
        .distinctUntilChanged()

private suspend fun scrubber(vault: suspend () -> Collection<String>): ((String) -> String)? =
    runCatchingCancellable { vault() }.getOrNull()?.let { values -> SecretScrubber(values).let { s -> { text: String -> s.scrub(text) } } }
