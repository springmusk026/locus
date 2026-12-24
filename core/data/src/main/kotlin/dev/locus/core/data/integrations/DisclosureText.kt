package dev.locus.core.data.integrations

import android.content.res.Resources
import dev.locus.core.agent.integrations.DisclosureLines
import dev.locus.core.data.R
import dev.locus.core.model.AiDisclosure

/**
 * The lines Locus adds to what the agent writes to other people (docs/design/ai-marks.md), in the app's language, or null
 * when [disclosure] is off. Only email names the user, and only as typed for it: the mailbox's display name is the
 * agent's ("Locus Agent"), and a GitHub post is public under an account that already says whose it is.
 */
fun disclosureLines(resources: Resources, disclosure: AiDisclosure): DisclosureLines? {
    if (!disclosure.enabled) return null
    val name = AiDisclosure.cleanName(disclosure.name)
    val email = if (name.isEmpty()) resources.getString(R.string.data_disclosure_email) else resources.getString(R.string.data_disclosure_email_for, name)
    return DisclosureLines(email, resources.getString(R.string.data_disclosure_post))
}
