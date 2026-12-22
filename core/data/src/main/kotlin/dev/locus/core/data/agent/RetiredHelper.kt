package dev.locus.core.data.agent

import dev.locus.core.llm.RetiredModelErrors
import dev.locus.core.model.ModelNames
import dev.locus.core.model.RetirementStatus

/**
 * What a helper's report says when its chosen helper model [model] was switched off ([status]) and it ran on the
 * chat's [chatModel] instead (docs/design/model-retirements.md): the parent and the user read it in the report, so
 * the fallback is never silent. In English, like the rest of a report the model reads.
 */
internal fun retiredHelperNote(model: String, status: RetirementStatus, chatModel: String): String =
    RetiredModelErrors.textFor(model, status).english +
        " This helper ran on the chat's own model (${ModelNames.display(chatModel)}) instead. Change the helper model in Settings."
