package dev.locus.feature.browser

import android.content.res.Resources
import dev.locus.core.browser.AddressRefusal

/** Why the address bar won't open what was typed, in the app's language ([AddressRefusal.english]). */
internal fun addressRefusalText(res: Resources, refusal: AddressRefusal): String = when (refusal) {
    AddressRefusal.NOT_WEB -> res.getString(R.string.browser_address_only_web)
}
