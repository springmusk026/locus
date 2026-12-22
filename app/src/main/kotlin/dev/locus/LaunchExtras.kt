package dev.locus

import android.os.Bundle
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.MutableCreationExtras

/**
 * MainActivity's ViewModel creation extras without the launch intent's extras (#752).
 *
 * On a fresh start, androidx hands an activity's intent extras to its ViewModels as the first values of their
 * `SavedStateHandle` ([DEFAULT_ARGS_KEY]). MainActivity is exported, so any app can start it with any extras, and
 * those would read as Locus's own saved state (the intents waiting in [PendingIntents], for one). No ViewModel of
 * MainActivity's takes arguments from its intent: an intent reaches Locus only through [PendingIntents.offer]. So the
 * defaults are empty, and a saved state holds only what Locus put in it.
 */
internal fun withoutLaunchExtras(extras: CreationExtras): CreationExtras =
    MutableCreationExtras(extras).apply { set(DEFAULT_ARGS_KEY, Bundle()) }
