package dev.locus

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * [IntentResults] over the app's no-backup storage, as Locus makes it, with its file work on [dispatcher]: by default
 * the test's main dispatcher ([dev.locus.core.testing.MainDispatcherRule]), so it runs at once and on no real thread.
 * A second one over the same storage is what a new process finds.
 */
internal fun intentResults(context: Context, dispatcher: CoroutineDispatcher = Dispatchers.Main): IntentResults =
    IntentResults(context, dispatcher, CoroutineScope(dispatcher))
