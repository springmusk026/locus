package dev.locus.core.integrations

import dev.locus.core.integrations.publish.AiMarks
import dev.locus.core.integrations.publish.PublishPage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The AI marks of published pages (docs/design/ai-marks.md). */
class AiMarksTest {
    private fun jsonLd(html: String) = Json.parseToJsonElement(Jsoup.parse(html).select("script[type=application/ld+json]").single().data()).jsonObject

    @Test
    fun `only a plain model id is public`() {
        listOf("gpt-5.2", "claude-opus-5-5", "google/gemma-3-27b-it", "llama3.3:8b", "publishers/google/models/gemini-3", "claude-opus-5@20260101").forEach { assertEquals(it, AiMarks.publicModel(it)) }
        listOf(
            null, "", " ", "https://llm.home.example/v1/m", "llm.home.example/m", "192.168.1.5:8080/m", "/data/user/0/m.gguf", "C:\\m.gguf",
            "arn:aws:bedrock:us-east-1:123456789012:inference-profile/x", "projects/my-company/locations/us/models/m", "accounts/ana/models/m",
            "ft:gpt-5.2:my-company::abc", "my model", "m\"><script>", "</script>", "[secret]", "m".repeat(200), "ana@home.example/m", "a//b", "m/",
        ).forEach { assertNull(AiMarks.publicModel(it), "$it") }
    }

    @Test
    fun `no value can close the data block or open a comment, and it reads back whole`() {
        val nasty = "</script><script>alert(1)</script><!-- <SCRIPT & \" \\ \u2028"
        val html = "<!doctype html><html><head>" + AiMarks.conversation(listOf(AiMarks.AiPart(nasty, nasty))) + "</head><body><p>after</p></body></html>"
        val doc = Jsoup.parse(html)
        assertEquals(1, doc.select("script").size, html)
        assertEquals("after", doc.body().text())
        assertFalse(Regex("[<>&]").containsMatchIn(doc.select("script").single().data()), html)
        val part = jsonLd(html)["hasPart"]!!.jsonArray.single().jsonObject
        assertEquals("Locus ($nasty)", part["creditText"]!!.jsonPrimitive.content)
        // The attributes can't be left either.
        val element = Jsoup.parseBodyFragment("<div" + AiMarks.attributes(AiMarks.AiPart(nasty, nasty)) + ">x</div>").select("div").single()
        assertEquals(nasty, element.attr("data-ai-model"))
        assertEquals("x", element.text())
    }

    @Test
    fun `an artifact a reply wrote gets its marks in the head, before anything of its own`() {
        val part = AiMarks.AiPart(null, "gpt-5.2")
        listOf(
            "<!DOCTYPE html>\n<html lang='en' data-x=\"a>b\"><head id=h><title>T</title></head><body><p>x</p></body></html>",
            "<html><body><p>x</p></body></html>",
            "<!doctype html><title>T</title><p>x</p>",
            "<!doctype html><html><header>x</header></html>",
            "<!doctype html><html><!-- c --><head><title>T</title></head><body><p>x</p></body></html>",
        ).forEach { page ->
            val html = PublishPage.artifactDocument(page, svg = false, title = "Chart", ai = part)
            val doc = Jsoup.parse(html)
            assertEquals("Locus", doc.head().select("meta[name=generator]").attr("content"), html)
            assertEquals(1, doc.head().select("script[type=application/ld+json]").size, html)
            assertEquals(Jsoup.parse(page).body().html(), doc.body().html())
            assertEquals(AiMarks.SCHEMA_AI, jsonLd(html)["digitalSourceType"]!!.jsonPrimitive.content)
            assertTrue(html.indexOf("charset") < 1024)
        }
        val fragment = PublishPage.artifactDocument("<canvas></canvas>", svg = false, title = "C", ai = AiMarks.AiPart(null, null))
        assertEquals("Locus", jsonLd(fragment)["creditText"]!!.jsonPrimitive.content)
    }
}
