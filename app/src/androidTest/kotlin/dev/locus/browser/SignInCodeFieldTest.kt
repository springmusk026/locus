package dev.locus.browser

import android.view.View
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.locus.core.browser.SensitiveWords
import org.json.JSONTokener
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The page helper's last check before a sign-in code typed in Locus goes into a page (`L.fillCode` in locus-agent.js),
 * in a real WebView. docs/design/browser.md, "A sign-in code, typed in the chat".
 */
@RunWith(AndroidJUnit4::class)
class SignInCodeFieldTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private var web: WebView? = null
    private val site = "https://accounts.example.com"
    private val field = "<input id=c autocomplete=one-time-code style='width:200px;height:30px'>"
    private val helper: String by lazy {
        SensitiveWords.forPageScript(instrumentation.targetContext.assets.open("locus-agent.js").bufferedReader().use { it.readText() })
            .replace("__LOCUS_SECRET__", "")
    }

    @After
    fun tearDown() {
        instrumentation.runOnMainSync { web?.destroy() }
    }

    /** Fills the code field that was there before [change]: the outcome, what the field holds, and whether the form was sent. */
    private fun fill(change: String = "", input: String = field, code: String = "123456", origin: String = site): String {
        load("<form action='/verify' onsubmit='window.sent=1;return false'>$input<button>Go</button></form>")
        return js(
            "(function(){var f=__locus.loginForm().fields.find(function(f){return f.kind==='code'}),el=document.getElementById('c');$change;" +
                "var r=__locus.fillCode('$origin',f.ref,'$code');return [r.ok||r.error,el.value,window.sent||0].join()})()",
        )
    }

    private fun takesCode(inputs: String): String {
        load("<form>$inputs</form>")
        return js("__locus.loginForm().fields.some(function(f){return f.takesCode})")
    }

    @Test
    fun theCodeGoesIntoTheFieldAndNothingIsSubmitted() {
        assertEquals("true,123456,0", fill())
        assertEquals("true,012345,0", fill(input = field.replace("id=c", "id=c type=number"), code = "012345"))
        assertTrue("123456" !in js("JSON.stringify(__locus.snapshot(true))"))
    }

    @Test
    fun aFieldThatTookItsPlaceGetsNothing() {
        assertEquals("gone,,0", fill("var n=el.cloneNode();el.replaceWith(n);el=n"))
        assertEquals("field,,0", fill("el.removeAttribute('autocomplete')"))
        assertEquals("password,,0", fill("el.type='password'"))
    }

    @Test
    fun aPageThatChangedGetsNothing() {
        assertEquals("password,,0", fill("el.form.insertAdjacentHTML('beforeend','<input type=password>')"))
        assertEquals("field,,0", fill("el.insertAdjacentHTML('beforebegin','<input autocomplete=one-time-code>')"))
        assertEquals("field,,0", fill("el.style.display='none'"))
        assertEquals("field,,0", fill("el.readOnly=true"))
        assertEquals("elsewhere,,0", fill("el.form.action='https://evil.example/x'"))
        assertEquals("elsewhere,,0", fill("el.form.querySelector('button').setAttribute('formaction','https://evil.example/x')"))
        assertEquals("moved,,0", fill(origin = "https://evil.example"))
    }

    @Test
    fun aCodeTheFieldCannotHoldIsRefused() {
        assertEquals("length,,0", fill("el.maxLength=5"))
        assertEquals("digits,,0", fill(input = field.replace("id=c", "id=c type=number"), code = "12ab56"))
    }

    @Test
    fun oneBoxOfASplitCodeTakesNoWholeCode() {
        val box = "<input name=otp style='width:30px;height:30px'>"
        assertEquals("true", takesCode(field))
        assertEquals("false", takesCode(box.repeat(6)))
        assertEquals("false", takesCode(box.replace("name=otp", "name=otp maxlength=1").repeat(6)))
        assertEquals("false", takesCode(field.replace("id=c", "readonly")))
    }

    private fun load(body: String) {
        val loaded = CountDownLatch(1)
        instrumentation.runOnMainSync {
            web?.destroy()
            web = WebView(instrumentation.targetContext).apply {
                settings.javaScriptEnabled = true
                measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY))
                layout(0, 0, WIDTH, HEIGHT)
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) = loaded.countDown()
                }
                loadDataWithBaseURL("$site/login", "<!doctype html><body>$body", "text/html", "utf-8", null)
            }
        }
        assertTrue(loaded.await(20, TimeUnit.SECONDS), "the page didn't load")
        js("(function(){$helper\n;return 1})()")
    }

    private fun js(script: String): String {
        val answered = CountDownLatch(1)
        var answer: String? = null
        instrumentation.runOnMainSync {
            checkNotNull(web).evaluateJavascript(script) { answer = it; answered.countDown() }
        }
        assertTrue(answered.await(20, TimeUnit.SECONDS), "the page didn't answer")
        return JSONTokener(answer ?: "null").nextValue().toString()
    }

    private companion object {
        const val WIDTH = 1080
        const val HEIGHT = 1920
    }
}
