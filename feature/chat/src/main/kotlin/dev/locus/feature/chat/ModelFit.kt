package dev.locus.feature.chat

import dev.locus.core.ui.providerName
import android.content.res.Resources
import androidx.annotation.StringRes
import dev.locus.core.agent.Compaction
import dev.locus.core.agent.LeftOut
import dev.locus.core.data.repository.ModelList
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.Fit
import dev.locus.core.llm.ModelCapabilities
import dev.locus.core.llm.ModelCapabilityResolver
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.llm.ModelRequirements
import dev.locus.core.llm.Need
import dev.locus.core.llm.Support
import dev.locus.core.model.Effort
import dev.locus.core.model.LeftOutMessages
import dev.locus.core.model.Message
import dev.locus.core.model.ModelRef
import dev.locus.core.model.Part
import dev.locus.core.model.sound

/**
 * What this chat's next request needs from a model (docs/design/model-capabilities.md): tools once the
 * chat has started (its tool list is fixed then; before that it follows the model picked, see
 * [dev.locus.core.data.repository.ChatOnlyRule]), vision when the context the model sees or the message
 * being written carries an image, room for the context so far, and reasoning when the chat chose a
 * thinking effort of its own. [messages] is the shown branch; only what's after the last compaction
 * checkpoint is sent, and audio only for a recording in [pending]: a model that can't listen reads an earlier one as a
 * note. A chat-only chat needs no tools at all (the caller clears it).
 */
internal fun chatNeeds(messages: List<Message>, pending: List<Part> = emptyList(), chosenEffort: Effort? = null, leftOut: LeftOutMessages? = null): ModelRequirements {
    val sent = LeftOut.view(Compaction.modelContext(messages), leftOut)
    return ModelRequirements.of(
        ChatRequest(system = "", messages = sent, tools = emptyList()),
        reasoning = chosenEffort != null && chosenEffort != Effort.OFF,
        pending = pending,
    ).copy(tools = messages.isNotEmpty(), audio = pending.any { it is Part.Attachment && it.sound != null })
}

/**
 * [chatNeeds] of the saved messages, with the composer's [pending] attachments and typed [text] added,
 * and reasoning wanted when the chat chose an effort of its own ([chosenEffort]) other than Off.
 */
internal fun ModelRequirements.withComposer(pending: List<Part.Attachment>, chosenEffort: Effort?, text: String = ""): ModelRequirements = copy(
    images = images || pending.any(ModelRequirements::isImage),
    contextTokens = contextTokens + pending.sumOf { if (ModelRequirements.isImage(it)) ModelRequirements.IMAGE_TOKENS else 50 } + (text.length + 3) / 4,
    recordings = ModelRequirements.recordings(pending) + recordings,
    reasoning = chosenEffort != null && chosenEffort != Effort.OFF,
    audio = pending.any { it.sound != null },
)

/** What [id] of [p] can do, from the provider's list, the catalogue (when on) and the built-in rules. */
internal fun capabilitiesOf(p: ChatProvider, id: String, lists: Map<String, ModelList>, catalog: ModelCatalogIndex?): ModelCapabilities =
    ModelCapabilityResolver.resolve(
        format = p.format,
        baseUrl = p.baseUrl,
        modelId = id,
        listed = (lists[p.id] as? ModelList.Loaded)?.models?.firstOrNull { it.id == id },
        catalog = catalog?.lookup(p.baseUrl, p.format, id),
        configuredContext = p.contextWindow?.takeIf { id == p.model },
        providerId = p.id,
    )

/**
 * Shown instead of sending when the chat's own model is known not to serve the message: images
 * attached to a model without vision, a context larger than its window, a model without tool calling.
 * [fit] is what the model lacks ([Fit.lacks]); the screen says it in its language ([fitReason]).
 * [suggestion] is a model the user has picked before (favourites, recents, backups, then each
 * provider's default) known to serve it, [suggestionProvider] its provider's saved name, shown in the app's
 * language ([suggestionText]). [text] is what was typed, given back on Cancel, [spoken] in voice mode.
 */
internal data class SendWarning(
    val model: String,
    val fit: Fit,
    val suggestion: ModelRef? = null,
    val suggestionTitle: String? = null,
    val text: String = "",
    val suggestionProvider: String? = null,
    val spoken: Boolean = false,
) {
    /** The suggested model, with its provider's name ([providerName]) when there is one: "GPT-5.2 (En este teléfono)". */
    fun suggestionText(resources: Resources): String? = suggestionTitle?.let { title ->
        suggestionProvider?.let { resources.getString(R.string.chat_sendwarning_model_at, title, resources.providerName(it)) } ?: title
    }

    fun title(resources: Resources): String = resources.getString(R.string.chat_sendwarning_title, model)

    fun body(resources: Resources): String {
        // The title already names the model.
        val reason = fitReason(resources, fit).orEmpty().replaceFirstChar { it.uppercase() }
        val suggested = suggestionText(resources)
        // Only the recording is the matter: the message would go, with the file instead of its sound.
        if (fit.lacks.filter { it.hard } == listOf(Need.AUDIO)) {
            return suggested?.let { resources.getString(R.string.chat_sendwarning_audio_suggest, it) } ?: resources.getString(R.string.chat_sendwarning_audio_choose)
        }
        return if (suggested != null) {
            resources.getString(R.string.chat_sendwarning_body_suggest, reason, suggested)
        } else {
            resources.getString(R.string.chat_sendwarning_body_choose, reason)
        }
    }
}

/**
 * The warning before sending, or null when the chat's model can serve [needs] (or nothing is known
 * against it: unknown abilities never block). [candidates] are the models to suggest, in order, with
 * their display titles.
 */
internal fun sendWarning(
    needs: ModelRequirements,
    current: ModelCapabilities,
    currentLabel: String,
    candidates: List<Triple<ModelRef, String, ModelCapabilities>>,
    text: String = "",
): SendWarning? {
    val fit = current.fit(needs)
    if (fit.usable) return null
    val missing = fit.lacks.filter { it.hard }.toSet()
    // A model known to cover what the chat's model lacks, and not known to lack anything else.
    val pick = candidates.firstOrNull { (_, _, caps) ->
        val f = caps.fit(needs)
        f.usable && missing.none { it in f.unconfirmed }
    }
    return SendWarning(currentLabel, fit, pick?.first, pick?.second, text)
}

/** What a need is called in "Vision not confirmed": lower case, for the middle of a sentence. */
@StringRes
private fun Need.labelRes(): Int = when (this) {
    Need.TOOLS -> R.string.chat_fit_need_tools
    Need.VISION -> R.string.chat_fit_need_vision
    Need.AUDIO -> R.string.chat_fit_need_audio
    Need.CONTEXT -> R.string.chat_fit_need_context
    Need.REASONING -> R.string.chat_fit_need_reasoning
    Need.STRUCTURED_OUTPUT -> R.string.chat_fit_need_structured
}

/** Joins [parts] as a list in the language's own way: "a, b, c". */
private fun Resources.joinList(parts: List<String>): String =
    parts.reduceOrNull { all, next -> getString(R.string.chat_fit_list_join, all, next) }.orEmpty()

/**
 * The hard lacks of [fit] in words, as the picker and the send warning say them: "no vision",
 * "context too small (128K, needs ~150K)"; null when nothing is lacking. Said from the [Need]s, not
 * from [Fit.reason], which is English.
 */
internal fun fitReason(resources: Resources, fit: Fit): String? {
    val lacks = fit.lacks.filter { it.hard }.takeIf { it.isNotEmpty() } ?: return null
    val window = fit.window
    return resources.joinList(
        lacks.map { need ->
            if (need == Need.CONTEXT && window != null) {
                resources.getString(R.string.chat_fit_lacks_context_window, Fit.tokensLabel(window), Fit.tokensLabel(fit.wanted))
            } else {
                resources.getString(need.lackingRes())
            }
        },
    )
}

/**
 * [dev.locus.core.llm.Fit.reason]'s English ("no vision, context too small (128K, needs ~150K)") in words,
 * as [fitReason] says it; null when it holds something else.
 */
internal fun lacksInWords(resources: Resources, english: String): String? {
    val said = mutableListOf<String>()
    var rest = english
    while (rest.isNotEmpty()) {
        val window = CONTEXT_WINDOW.find(rest)
        val need = Need.entries.firstOrNull { rest.startsWith(it.lacking) && rest.drop(it.lacking.length).let { r -> r.isEmpty() || r.startsWith(", ") } }
        val (text, length) = when {
            window != null -> resources.getString(R.string.chat_fit_lacks_context_window, window.groupValues[1], window.groupValues[2]) to window.value.length
            need != null -> resources.getString(need.lackingRes()) to need.lacking.length
            else -> return null
        }
        said += text
        rest = rest.drop(length).removePrefix(", ")
    }
    return said.takeIf { it.isNotEmpty() }?.let { resources.joinList(it) }
}

/** How [dev.locus.core.llm.Fit] says a window that is too small. */
private val CONTEXT_WINDOW = Regex("""^context too small \(([^,()]+), needs ~([^()]+)\)""")

@StringRes
private fun Need.lackingRes(): Int = when (this) {
    Need.TOOLS -> R.string.chat_fit_lacks_tools
    Need.VISION -> R.string.chat_fit_lacks_vision
    Need.AUDIO -> R.string.chat_fit_lacks_audio
    Need.CONTEXT -> R.string.chat_fit_lacks_context
    Need.REASONING -> R.string.chat_fit_lacks_reasoning
    Need.STRUCTURED_OUTPUT -> R.string.chat_fit_lacks_structured
}

/**
 * The sheet's compact chips for what a model is known to do: its window ("200K"), then Tools, Vision, Audio
 * and Reasoning when known yes. A "no" or unknown shows no chip; for this chat the row says more.
 */
internal fun capabilityChips(resources: Resources, caps: ModelCapabilities): List<String> = listOfNotNull(
    caps.contextWindow?.let { Fit.tokensLabel(it) },
    resources.getString(R.string.chat_modelsheet_chip_tools).takeIf { caps.tools == Support.YES },
    resources.getString(R.string.chat_modelsheet_chip_vision).takeIf { caps.vision == Support.YES },
    resources.getString(R.string.chat_modelsheet_chip_audio).takeIf { caps.audio == Support.YES },
    resources.getString(R.string.chat_modelsheet_chip_reasoning).takeIf { caps.reasoning == Support.YES },
)

/** The picker's line for a model that can't serve this chat: "Can't use here: no vision". */
internal fun cantUseLabel(resources: Resources, fit: Fit): String? =
    fitReason(resources, fit)?.let { resources.getString(R.string.chat_modelsheet_cant_use, it) }

/** The picker's quiet note for needs nobody could confirm: "Vision not confirmed". */
internal fun unconfirmedLabel(resources: Resources, fit: Fit): String? =
    fit.unconfirmed.filter { it.hard }.takeIf { it.isNotEmpty() }
        ?.let { needs -> resources.joinList(needs.map { resources.getString(it.labelRes()) }) }
        ?.replaceFirstChar { it.uppercase() }
        ?.let { resources.getString(R.string.chat_modelsheet_not_confirmed, it) }
