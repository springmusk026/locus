package dev.locus.core.markdown.code

/** Which rules each language is read by. A grammar is built when its language is first shown. */
internal object Grammars {
    /** What [code] in [language] starts as: a page's text, or code. */
    fun root(language: CodeLanguage, code: CharSequence): Frame {
        val page = pages[language]?.takeIf { language != CodeLanguage.PHP || startsAsPage(code) }
        return if (page != null) TextFrame(page.value, Grammar()) else CodeFrame(codes.getValue(language).value)
    }

    /** PHP is often quoted without its `<?php`; only its first character tells, so more text never changes the answer. */
    private fun startsAsPage(code: CharSequence): Boolean = code.firstOrNull { it > ' ' } == '<'

    private val pages: Map<CodeLanguage, Lazy<Markup>> = mapOf(
        CodeLanguage.HTML to lazy { Html },
        CodeLanguage.XML to lazy { Markup(embedded = pageCode { JavaScriptGrammar }, embeddedIn = setOf("svg", "html")) },
        CodeLanguage.VUE to lazy { Markup(braces = { TypeScriptGrammar }, embedded = pageCode { TypeScriptGrammar }) },
        CodeLanguage.SVELTE to lazy { Markup(braces = { TypeScriptGrammar }, embedded = pageCode { TypeScriptGrammar }, blocks = true) },
        CodeLanguage.PHP to lazy { Markup(templates = listOf("<?php", "<?=", "<?").map { Hole(it, "?>", { PhpGrammar }) }, embedded = pageCode { JavaScriptGrammar }) },
        CodeLanguage.ERB to lazy { Markup(templates = listOf("<%=", "<%-", "<%").map { Hole(it, "%>", { RubyGrammar }) }, embedded = pageCode { JavaScriptGrammar }) },
    )

    private val Html by lazy { Markup(embedded = pageCode { JavaScriptGrammar }) }

    private fun pageCode(script: () -> Grammar): Map<String, () -> Grammar> = mapOf("script" to script, "style" to { ScssGrammar })

    private val codes: Map<CodeLanguage, Lazy<Grammar>> = CodeLanguage.entries.associateWith { language -> lazy { grammarOf(language) } }

    private fun grammarOf(language: CodeLanguage): Grammar = appLanguage(language) ?: scriptLanguage(language) ?: dataLanguage(language) ?: otherLanguage(language) ?: Grammar()

    private fun appLanguage(language: CodeLanguage): Grammar? = when (language) {
        CodeLanguage.C -> CGrammar
        CodeLanguage.CPP -> CppGrammar
        CodeLanguage.CSHARP -> CSharpGrammar
        CodeLanguage.DART -> DartGrammar
        CodeLanguage.GO -> GoGrammar
        CodeLanguage.GROOVY -> GroovyGrammar
        CodeLanguage.JAVA -> JavaGrammar
        CodeLanguage.KOTLIN -> KotlinGrammar
        CodeLanguage.RUST -> RustGrammar
        CodeLanguage.SCALA -> ScalaGrammar
        CodeLanguage.SWIFT -> SwiftGrammar
        else -> null
    }

    private fun scriptLanguage(language: CodeLanguage): Grammar? = when (language) {
        CodeLanguage.COFFEESCRIPT -> CoffeeScriptGrammar
        CodeLanguage.JAVASCRIPT -> JavaScriptGrammar
        CodeLanguage.TYPESCRIPT -> TypeScriptGrammar
        CodeLanguage.TSX -> TsxGrammar
        CodeLanguage.PERL -> PerlGrammar
        CodeLanguage.PHP -> PhpGrammar
        CodeLanguage.PYTHON -> PythonGrammar
        CodeLanguage.RUBY -> RubyGrammar
        CodeLanguage.SHELL -> ShellGrammar
        CodeLanguage.CONSOLE -> ConsoleGrammar
        CodeLanguage.DOCKERFILE -> DockerfileGrammar
        CodeLanguage.MAKEFILE -> MakefileGrammar
        else -> null
    }

    private fun dataLanguage(language: CodeLanguage): Grammar? = when (language) {
        CodeLanguage.JSON -> JsonGrammar
        CodeLanguage.CSS -> CssGrammar
        CodeLanguage.SCSS -> ScssGrammar
        CodeLanguage.YAML -> YamlGrammar
        CodeLanguage.TOML -> TomlGrammar
        CodeLanguage.INI -> IniGrammar
        CodeLanguage.ENV -> EnvGrammar
        CodeLanguage.HCL -> HclGrammar
        CodeLanguage.SQL -> SqlGrammar
        CodeLanguage.GRAPHQL -> GraphQlGrammar
        CodeLanguage.PROTO -> ProtoGrammar
        CodeLanguage.CMAKE -> CMakeGrammar
        else -> null
    }

    private fun otherLanguage(language: CodeLanguage): Grammar? = OtherGrammars[language]?.value
}
