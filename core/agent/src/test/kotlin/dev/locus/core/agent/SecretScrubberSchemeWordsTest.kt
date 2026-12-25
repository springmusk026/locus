package dev.locus.core.agent

import kotlin.test.Test
import kotlin.test.assertEquals

/** Ordinary words after "basic" and "bearer" stay; whatever could be a credential goes (#964). Every value here is fake. */
class SecretScrubberSchemeWordsTest {
    private val scrubber = SecretScrubber()

    @Test
    fun `ordinary words after basic and bearer stay`() {
        val texts = listOf(
            "A basic understanding of it, bearer certificates",
            "Basic knowledge of JavaScript.",
            "some basic JavaScript, basic TypeScript!",
            "basic problem-solving, basic input/output and basic step-by-step instructions",
            "HTTP Basic authentication and Bearer authentication (RFC 6750)",
            "**Basic functions**: _some basic arithmetic_",
            "BASIC INSTRUCTIONS",
            "the basic password rules",
            "basic dictionary's words",
            "a \"basic understanding\", he said",
            "{\"level\":\"basic knowledge\",\"n\":1}",
            "\"a basic introduction\\nto it\"",
            "<li>basic vocabulary</li>",
            "bearer securities and bearer instruments",
            "a basic\nunderstanding",
        )
        for (text in texts) assertEquals(text, scrubber.scrub(text))
    }

    @Test
    fun `whatever could be a credential after them goes`() {
        val cases = listOf(
            "Authorization: Bearer opensesame" to "Authorization: Bearer [secret]",
            "Authorization: Basic opensesame" to "Authorization: Basic [secret]",
            "Authorization: Bearer certificates" to "Authorization: Bearer [secret]",
            "{\"Authorization\": \"Bearer opensesame\"}" to "{\"Authorization\": \"Bearer [secret]\"}",
            "header(\"Authorization\", \"Basic opensesame\")" to "header(\"Authorization\", \"Basic [secret]\")",
            "headers['X-Auth'] = 'basic opensesame'" to "headers['X-Auth'] = 'basic [secret]'",
            "token: basic opensesame" to "token: basic [secret]",
            "use bearer opensesame here" to "use bearer [secret] here",
            "use Bearer abcdefghijkl here" to "use Bearer [secret] here",
            "use basic dXNlcjpodW50ZXIy here" to "use basic [secret] here",
            "use basic dXNlcjpwYXNz here" to "use basic [secret] here",
            "use basic hunter2hunter2 here" to "use basic [secret] here",
            "use basic mysecretvalue here" to "use basic [secret] here",
            "use basic JFVFYOXMTL here" to "use basic [secret] here",
            "use basic rhXdpZnm here" to "use basic [secret] here",
            "use basic opensesame= here" to "use basic [secret] here",
            "use basic opensesame_99 here" to "use basic [secret] here",
            "use basic opensesame!x here" to "use basic [secret]!x here",
        )
        for ((text, expected) in cases) assertEquals(expected, scrubber.scrub(text), text)
    }

    @Test
    fun `a credential right after such a word still goes`() {
        assertEquals("basic password: [secret]", scrubber.scrub("basic password: hunter2hunter2"))
        assertEquals("basic token-bearer [secret]", scrubber.scrub("basic token-bearer abcdefgh1234"))
    }
}
