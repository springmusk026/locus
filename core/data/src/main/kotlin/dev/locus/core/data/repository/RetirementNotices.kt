package dev.locus.core.data.repository

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.model.ModelRetirements
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RetirementPhase
import dev.locus.core.model.RetirementStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Where screens read model retirements (docs/design/model-retirements.md): [ModelRetirements] at [clock]'s time, and
 * the chat banners the user dismissed. A dismissal is kept per chat, model and phase (before or after the day), so the
 * banner comes back once the model is switched off, and for another retiring model. Kept without a database column,
 * in a small preferences file like [dev.locus.core.data.tasks.TaskDraftMarks]: only a tap on the banner's Dismiss
 * writes it, and a lost file only shows a banner again. A restored backup comes without it.
 *
 * Nothing is read until the first use of [dismissed] or [dismiss], which read on the caller's thread: off Main. A null
 * [prefs] keeps dismissals in memory (tests).
 */
@Singleton
class RetirementNotices private constructor(private val prefs: Lazy<SharedPreferences?>, private val clock: () -> Long) {
    constructor(prefs: SharedPreferences?, clock: () -> Long = System::currentTimeMillis) : this(lazyOf(prefs), clock)

    @Inject constructor(@ApplicationContext context: Context) :
        this(lazy { context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE) }, System::currentTimeMillis)

    private val state = lazy { MutableStateFlow(prefs.value?.all.orEmpty().keys.toSet()) }

    fun now(): Instant = Instant.ofEpochMilli(clock())

    /** [provider]'s [model] (its default when null) now. */
    fun status(provider: ProviderConfig, model: String? = null): RetirementStatus? = ModelRetirements.status(provider, now(), model)

    /** The keys ([key]) of [conversationId]'s dismissed banners. Cold: the file is read when this is collected. */
    fun dismissed(conversationId: String): Flow<Set<String>> {
        val prefix = "$conversationId$SEPARATOR"
        return flow { emitAll(state.value) }.map { all -> all.filterTo(HashSet()) { it.startsWith(prefix) } as Set<String> }.distinctUntilChanged()
    }

    /** Dismiss on [conversationId]'s banner for [model] in [phase]. */
    @Synchronized
    fun dismiss(conversationId: String, model: String, phase: RetirementPhase) {
        val key = key(conversationId, model, phase)
        state.value.update { it + key }
        prefs.value?.edit()?.putBoolean(key, true)?.apply()
    }

    companion object {
        private const val FILE = "retirement_notices"
        private const val SEPARATOR = "/"

        fun key(conversationId: String, model: String, phase: RetirementPhase) = "$conversationId$SEPARATOR${model.trim().lowercase()}$SEPARATOR${phase.name}"
    }
}
