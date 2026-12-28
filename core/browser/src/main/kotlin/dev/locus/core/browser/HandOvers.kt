package dev.locus.core.browser

import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.model.SiteOrigin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** A chat's agent handed its browser to the user (`browser_ask_user`) and waits: its [message], and the field for a code if there is one. */
data class HandOver(val message: String, val code: CodeStep? = null)

/** What a code field needs from the page of the calling chat. The app's is [AgentBrowser]; tests use a fake page. */
internal interface CodePage {
    /** The page is on screen now, so the user can type into it. */
    suspend fun onScreen(): Boolean

    /** The active tab's top-frame URL, by the browser's own record. */
    suspend fun url(): String?

    suspend fun vouched(origin: String): Boolean

    suspend fun form(): LoginForm?

    /** Fills [code] into [offer]'s field if the offer still stands and everything about it still holds; whether it did. */
    suspend fun fill(offer: CodeOffer, code: String): Boolean
}

/**
 * The hand-overs under way, by chat, and the sign-in code the user may type for one of them outside the page
 * (docs/design/browser.md, "A sign-in code, typed in the chat").
 *
 * Everything happens inside the waiting tool call ([run]), so a stopped run takes its offer with it. A hand-over gets at
 * most one offer, made when it starts; [end] closes it for good. Nothing here is stored.
 */
class HandOvers(private val clock: () -> Long) {
    private val all = MutableStateFlow<Map<String, HandOver>>(emptyMap())

    /** The hand-overs waiting for the user, by the chat (or helper) whose browser it is. */
    val waiting: StateFlow<Map<String, HandOver>> = all.asStateFlow()

    private val given = GivenCodes(clock)

    /** One hand-over's code: whether its page is still the one it started with. */
    private class Watch {
        var over: CodeEnd? = null
        var offer: CodeOffer? = null
    }

    private val watches = HashMap<String, Watch>()

    /** [key]'s page changed, or the user went to it: a code for what was there before is refused from now on. Any thread. */
    fun end(key: String, reason: CodeEnd) {
        synchronized(watches) {
            val watch = watches[key] ?: return
            if (watch.over == null) watch.over = reason
            watch.offer?.end(reason)
        }
    }

    /** What [key]'s results are scrubbed of ([GivenCodes]). */
    fun codes(key: String): List<String> = given.of(key)

    /** Chat [key] was deleted. */
    fun forget(key: String) {
        end(key, CodeEnd.CHANGED)
        given.forget(key)
    }

    /**
     * Waits until [done] (the user handed back) or a code was filled, which ends the hand-over the same way. Returns the
     * site the user gave a code to, or null.
     */
    internal suspend fun run(key: String, message: String, page: CodePage, done: CompletableDeferred<Unit>): String? {
        val watch = Watch()
        synchronized(watches) { watches[key] = watch }
        all.update { it + (key to HandOver(message)) }
        try {
            return coroutineScope {
                var site: String? = null
                val code = launch {
                    site = takeCode(key, watch, page)
                    if (site != null) done.complete(Unit)
                }
                done.await()
                // Handed back first: a code typed now has nowhere to go.
                if (site == null) end(key, CodeEnd.OPENED)
                code.cancelAndJoin()
                site
            }
        } finally {
            end(key, CodeEnd.OPENED)
            synchronized(watches) { if (watches[key] === watch) watches.remove(key) }
            all.update { it - key }
        }
    }

    /** Offers the field, if there's one, and fills the code it gets. The site it went to, or null. */
    private suspend fun takeCode(key: String, watch: Watch, page: CodePage): String? =
        pageAnswer { offer(page) }?.takeIf { publish(key, watch, it) }?.let { offer ->
            val code = await(offer)
            val failed = if (code == null || offer.over != null) offer.over ?: CodeEnd.FAILED else fill(key, offer, code, page)
            if (failed != null) show(key, CodeStep.Ended(failed))
            SiteOrigin.host(offer.origin).takeIf { failed == null }
        }

    /** The code given for [offer] in time; the offer ends when its time is up. */
    private suspend fun await(offer: CodeOffer): CodeOffer.Answer.Code? {
        val until = clock() + LIMIT_MS
        val answer = withTimeoutOrNull(LIMIT_MS) { offer.answer.await() }
        if (answer == null || clock() >= until) offer.end(CodeEnd.TIMED_OUT)
        return answer as? CodeOffer.Answer.Code
    }

    /** Fills [code] when the page is still the one [offer] was for: null when it did, or why not. */
    private suspend fun fill(key: String, offer: CodeOffer, code: CodeOffer.Answer.Code, page: CodePage): CodeEnd? {
        show(key, CodeStep.Filling(offer.origin))
        // The page as it is now, by every rule of the offer: another field, document or site ends it.
        if (pageAnswer { offer(page) }?.sameAs(offer) != true) offer.end(CodeEnd.CHANGED)
        offer.over?.let { return it }
        // Before it reaches the page, so nothing the page does with it can come back unscrubbed.
        given.add(key, listOf(code.code))
        // From here the code may be in the page, whatever ended the offer meanwhile: never say that it isn't.
        return CodeEnd.FAILED.takeIf { pageAnswer { page.fill(offer, code.code) } != true }
    }

    /** The offer for the page as it is now, when every condition holds. */
    private suspend fun offer(page: CodePage): CodeOffer? {
        val origin = if (page.onScreen()) null else origin(page)
        val form = origin?.let { page.form() }
        val field = origin?.let { CodeRules.field(form, it) }
        val doc = form?.doc
        return if (field == null || doc == null) null else CodeOffer(origin, field.ref, doc, field.maxLength ?: 0)
    }

    private suspend fun origin(page: CodePage): String? {
        val url = page.url()
        val vouched = SiteOrigin.of(url)?.let { page.vouched(it) } == true
        val taint = currentCoroutineContext()[ToolCallContext]?.taint
        return CodeRules.origin(url, taint?.sources, taint?.trustedHosts.orEmpty()) { vouched }
    }

    /** Shows [offer] unless the page changed, or was opened, while it was looked at. */
    private fun publish(key: String, watch: Watch, offer: CodeOffer): Boolean {
        synchronized(watches) {
            if (watch.over != null) return false
            watch.offer = offer
        }
        show(key, CodeStep.Offered(offer))
        return true
    }

    private fun show(key: String, step: CodeStep) = all.update { now -> now[key]?.let { now + (key to it.copy(code = step)) } ?: now }

    companion object {
        /** How long a code may be typed for one hand-over: as long as a browser call waits for the user ([BrowserControl.WAIT_MS]). */
        const val LIMIT_MS = BrowserControl.WAIT_MS

        /** What the model reads after the user gave a code to [site]. */
        fun gaveCode(site: String): String =
            "The user typed the one-time code in Locus, and Locus filled it into the page on $site. You never see the code, and Locus didn't submit " +
                "the form. If the page is still waiting for it, continue the sign-in with the page's own button; don't ask the user for the code again " +
                "unless the page says it was wrong."
    }
}

/** A page that can't be asked (closed, hung, a dialog over it) means no code; the hand-over itself goes on. */
private suspend fun <T> pageAnswer(ask: suspend () -> T?): T? = try {
    ask()
} catch (_: ToolException) {
    null
}
