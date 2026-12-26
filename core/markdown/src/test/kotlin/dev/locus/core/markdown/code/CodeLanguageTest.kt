package dev.locus.core.markdown.code

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CodeLanguageTest {

    @Test
    fun `files are known by their extension or their whole name`() {
        val cases = mapOf(
            "src/App.jsx" to CodeLanguage.JAVASCRIPT, "a.tsx" to CodeLanguage.TSX, "a.mts" to CodeLanguage.TYPESCRIPT, "x/Main.KT" to CodeLanguage.KOTLIN,
            "build.gradle" to CodeLanguage.GROOVY, "A.scala" to CodeLanguage.SCALA, "a.h" to CodeLanguage.C, "a.mm" to CodeLanguage.CPP,
            "x/Dockerfile" to CodeLanguage.DOCKERFILE, "Dockerfile.dev" to CodeLanguage.DOCKERFILE, "Makefile" to CodeLanguage.MAKEFILE,
            ".bashrc" to CodeLanguage.SHELL, "Gemfile" to CodeLanguage.RUBY, "BUILD" to CodeLanguage.PYTHON, "a.css" to CodeLanguage.CSS, "a.less" to CodeLanguage.SCSS,
            "a.vue" to CodeLanguage.VUE, "a.svg" to CodeLanguage.XML, "a.yml" to CodeLanguage.YAML, "a.properties" to CodeLanguage.INI, "a.sql" to CodeLanguage.SQL,
        )
        cases.forEach { (name, language) -> assertEquals(language, CodeLanguage.forFile(name), name) }
        listOf("notes.txt", "notes", "README.md", "", "a.").forEach { assertNull(CodeLanguage.forFile(it), it) }
    }

    /** Every extension Files coloured before the scanner was Locus's own. */
    @Test
    fun `no file type lost its colours`() {
        val before = "py pyw pyi bzl star kt kts java gradle groovy scala sc js mjs cjs jsx vue svelte json jsonc json5 geojson ipynb webmanifest ts tsx mts cts c h " +
            "cpp cc cxx c++ hpp hh hxx ino m mm cs csx rs go rb erb rake gemspec php swift dart pl pm t coffee sh bash zsh ksh fish command mk mak " +
            "css scss sass less sql yaml yml toml ini cfg conf properties xml xsd xsl plist html htm xhtml svg lua r hs ex exs " +
            "clj zig nim jl proto graphql gql tf hcl env diff patch bat cmd ps1 vb f90 asm s elm ml fs sol cmake"
        assertEquals(emptyList(), before.split(' ').filter { CodeLanguage.forFile("x.$it") == null })
    }

    /** One line in each language with a keyword, a string and a comment (or what stands for them). */
    @Test
    fun `every language has rules of its own`() {
        val poor = CodeLanguage.entries.filter { language ->
            val sample = "if true from select add a = \"b\" <a b='c'>\n// c\n# c\n-- c\n; c\n<!-- c -->\n/* c */\n(* c *)\n' c\n! c\nREM c\n+ d\n- d\n@@ d\n"
            val spans = scanCode(sample, language)
            (0 until spans.size).map(spans::role).toSet().size < 3
        }
        assertEquals(emptyList(), poor)
    }

    @Test
    fun `no word means two languages`() {
        assertTrue(CodeLanguage.entries.all { language -> language.name.lowercase().let { CodeLanguage.forTag(it) ?: language } == language })
        assertEquals(CodeLanguage.CSHARP, CodeLanguage.forTag("C#"))
        assertNull(CodeLanguage.forTag("text"))
    }
}
