package dev.locus.feature.settings.ondevice

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.ondevice.gguf.HfError
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** A Hugging Face error reads in the app's language; in English, exactly the error's own message (#578). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HubErrorTextTest {

    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        return context.createConfigurationContext(config).resources
    }

    private val english = resources(Locale.US)
    private val spanish = resources(Locale.forLanguageTag("es"))

    private val errors = listOf(
        HfError.RateLimited(null), HfError.RateLimited(30), HfError.RateLimited(300), HfError.Gated("meta-llama/Llama-3"),
        HfError.NotFound("model.gguf in a/b"), HfError.Http(500), HfError.Malformed("no commit"),
    )

    @Test
    fun `in English each says the error's message`() {
        errors.forEach { assertEquals(it.message, Problem.of(it).message.asString(english)) }
    }

    @Test
    fun `in Spanish none is left in English`() {
        errors.forEach { assertNotEquals(it.message, Problem.of(it).message.asString(spanish), it.message) }
        assertEquals(
            "Hugging Face está limitando las solicitudes desde esta red. Vuelve a intentarlo en 30 s.",
            Problem.of(HfError.RateLimited(30)).message.asString(spanish),
        )
    }
}
