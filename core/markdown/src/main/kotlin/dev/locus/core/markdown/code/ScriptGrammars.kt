package dev.locus.core.markdown.code

// Scripting languages, and what is written like a shell script.

private const val JS_WORDS = "async await break case catch class const continue debugger default delete do else enum export extends false finally for from " +
    "function get if implements import in instanceof interface let new null of package private protected public return set static super switch this throw true " +
    "try typeof undefined var void while with yield"

private const val TS_WORDS = "abstract any as asserts bigint boolean constructor declare global infer is keyof module namespace never number object override " +
    "readonly require satisfies string symbol type unique unknown"

private val JsQuotes = listOf(DoubleQuote, SingleQuote, Quote("`", lines = true, holes = DollarHole))

/** The code inside `{…}` in JSX is the file's own language. */
private fun jsxOf(grammar: () -> Grammar): Markup = Markup(jsx = true, braces = grammar)

private val JavaScriptJsx by lazy { jsxOf { JavaScriptGrammar } }
private val TypeScriptJsx by lazy { jsxOf { TsxGrammar } }

/** Any JavaScript may hold JSX: a `<` where a value should start means nothing else there. */
internal val JavaScriptGrammar: Grammar by lazy {
    Grammar(
        keywords = words(JS_WORDS, "boolean"),
        comments = SlashComments,
        quotes = JsQuotes,
        specials = listOf(jsx({ JavaScriptJsx }, generics = false), RegexLiteral),
        specialAt = "</",
        wordStart = "$",
        wordPart = "$",
    )
}

/** TypeScript outside `.tsx` has `<Type>value` where JSX would be. */
internal val TypeScriptGrammar: Grammar by lazy {
    Grammar(
        keywords = words(JS_WORDS, TS_WORDS),
        comments = SlashComments,
        quotes = JsQuotes,
        specials = listOf(RegexLiteral),
        specialAt = "/",
        wordStart = "$",
        wordPart = "$",
    )
}

internal val TsxGrammar: Grammar by lazy {
    Grammar(
        keywords = words(JS_WORDS, TS_WORDS),
        comments = SlashComments,
        quotes = JsQuotes,
        specials = listOf(jsx({ TypeScriptJsx }, generics = true), RegexLiteral),
        specialAt = "</",
        wordStart = "$",
        wordPart = "$",
    )
}

private val HashHole = listOf(Hole("#{", "}"))

internal val CoffeeScriptGrammar by lazy {
    Grammar(
        keywords = words(
            "Infinity NaN and arguments await break by case catch class continue debugger delete do else export extends extending false finally for from " +
                "if import in instanceof is isnt loop new no not null of off on or own return super switch then this throw true try typeof undefined " +
                "unless until wait when while yes yield",
        ),
        comments = listOf(Comment("###", "###"), Comment("#")),
        quotes = listOf(
            Quote("\"\"\"", lines = true, holes = HashHole), TripleSingleQuote, Quote("///", lines = true, holes = HashHole),
            Quote("\"", lines = true, holes = HashHole), Quote("'", lines = true), Quote("`", lines = true),
        ),
        specials = listOf(RegexArgument),
        specialAt = "/",
        wordStart = "$",
        wordPart = "$",
    )
}

internal val PerlGrammar by lazy {
    Grammar(
        keywords = words(
            "__DATA__ __END__ __FILE__ __LINE__ __PACKAGE__ and cmp continue do else elsif eq eval for foreach ge goto gt if last le local lt my ne next no " +
                "not or our package print redo ref require return say sub undef unless until use while xor",
        ),
        // Not `$#list`, a list's last index.
        comments = listOf(Comment("#", place = Place.WordStart)),
        quotes = listOf(Quote("\"", lines = true), Quote("'", lines = true), Quote("`", lines = true)),
        specials = listOf(PerlPod, heredoc(strict = true), PerlVariable, RegexArgument),
        specialAt = "=<$/",
        wordRule = PerlQuote,
        wordStart = "$",
    )
}

internal val PhpGrammar by lazy {
    Grammar(
        keywords = words(
            "__halt_compiler abstract and array as bool break callable case catch class clone const continue declare default die do echo else elseif empty " +
                "enddeclare endfor endforeach endif endswitch endwhile enum eval exit extends false final finally float fn for foreach function global goto " +
                "if implements include include_once instanceof insteadof int interface isset list match mixed namespace never new null or print private " +
                "protected public readonly require require_once return self static string switch throw trait true try unset use var void while xor yield",
        ),
        comments = listOf(Comment("//"), Comment("#", unless = '['), Comment("/*", "*/")),
        quotes = listOf(Quote("\"", lines = true, holes = listOf(Hole("{$", "}"))), Quote("'", lines = true), Quote("`", lines = true)),
        specials = listOf(heredoc(mark = "<<<"), BracketAttribute),
        specialAt = "<#",
        annotations = false,
        wordStart = "$",
        wordPart = "$",
    )
}

internal val PythonGrammar by lazy {
    val plain = listOf(TripleQuote, TripleSingleQuote, DoubleQuote, SingleQuote)
    val holes = listOf(Hole("{", "}", literalTwice = true))
    val formatted = plain.map { Quote(it.open, lines = it.lines, holes = holes) }
    Grammar(
        keywords = words(
            "False None True and as assert async await break case class continue def del elif else except finally for from global if import in is lambda " +
                "match nonlocal not or pass raise return try while with yield",
        ),
        comments = listOf(Comment("#")),
        quotes = plain,
        prefixed = listOf("r", "u", "b", "br", "rb").associateWith { plain } + listOf("f", "fr", "rf", "t", "tr", "rt").associateWith { formatted },
    )
}

internal val RubyGrammar by lazy {
    Grammar(
        keywords = words(
            "__ENCODING__ __END__ __FILE__ __LINE__ BEGIN END alias and attr_accessor attr_reader attr_writer begin break case class def defined? do else " +
                "elsif end ensure extend false for if in include module next nil not or private protected public raise redo require require_relative rescue " +
                "retry return self super then true undef unless until when while yield",
        ),
        comments = listOf(Comment("=begin", "\n=end", place = Place.FirstColumn), Comment("#")),
        quotes = listOf(Quote("\"", lines = true, holes = HashHole), Quote("'", lines = true), Quote("`", lines = true, holes = HashHole)),
        specials = listOf(heredoc(strict = true), RegexArgument, RubyPercent),
        specialAt = "</%",
        wordPart = "?!",
    )
}

private const val SHELL_WORDS = "alias bg bind break builtin caller case cd command compgen complete compopt continue declare dirs disown do done echo elif " +
    "else enable esac eval exec exit export false fc fg fi for function getopts hash help history if in jobs kill let local logout popd printf pushd pwd " +
    "read readonly return select set shift shopt source sudo suspend test then time trap true type ulimit umask unalias unset until wait while"

private val ShellHoles: List<Hole> = listOf(Hole("$(", ")"), Hole("\${", "}", { ShellParameterGrammar }))

/** `${name:-default}` in double quotes: an apostrophe there is text. */
private val ShellParameterGrammar: Grammar by lazy {
    Grammar(
        quotes = listOf(Quote("\"", lines = true, holes = ShellHoles)),
        specials = listOf(ShellCommand),
        specialAt = "$",
        annotations = false,
        escapes = true,
    )
}

/** `$(…)` in a parameter's default: commands again. */
private val ShellCommand = Special { scanner, _ ->
    val command = scanner.sees("$(")
    if (command) {
        scanner.take(scanner.at + 2, CodeRole.Mark)
        scanner.open(CodeFrame(ShellGrammar, ")"))
    }
    command
}

/** In `$(case $x in a) … esac)`, the bracket after the pattern doesn't end the command. */
private val ShellCase = WordRule { scanner, frame, end ->
    when (scanner.code.substring(scanner.at, minOf(end, scanner.at + LONGEST_CASE))) {
        "case" -> if (frame.close == ")" && scanner.before(scanner.at) in "\n;(|&") frame.nesting++
        "esac" -> if (frame.nesting > 0) frame.nesting--
    }
    false
}

private const val LONGEST_CASE = 5

private fun shell(lines: Boolean) = Grammar(
    keywords = words(SHELL_WORDS),
    comments = listOf(Comment("#", place = Place.WordStart)),
    quotes = listOf(Quote("$'", "'", lines = lines), Quote("\"", lines = lines, holes = ShellHoles), Quote("'", lines = lines, escape = Escape.None)),
    specials = listOf(heredoc()),
    specialAt = "<",
    wordRule = ShellCase,
    annotations = false,
    escapes = true,
    // `--set-default` and `do-release` aren't the shell's words.
    wordPart = "-",
)

/** A shell's quotes go on over line breaks. */
internal val ShellGrammar: Grammar by lazy { shell(lines = true) }

internal val ConsoleGrammar: Grammar by lazy { shell(lines = false) }

internal val DockerfileGrammar by lazy {
    Grammar(
        keywords = words(
            "add arg as cmd copy entrypoint env expose from healthcheck label maintainer onbuild run shell stopsignal user volume workdir",
        ),
        ignoreCase = true,
        comments = listOf(Comment("#", place = Place.LineStart)),
        quotes = listOf(Quote("\"", holes = ShellHoles), Quote("'", escape = Escape.None)),
        specials = listOf(heredoc()),
        specialAt = "<",
        annotations = false,
        escapes = true,
        wordPart = "-",
    )
}

internal val MakefileGrammar by lazy {
    Grammar(
        keywords = words(SHELL_WORDS, "define endef ifdef ifndef ifeq ifneq endif include -include override export unexport vpath"),
        comments = listOf(Comment("#", place = Place.WordStart)),
        quotes = listOf(Quote("\"", holes = ShellHoles), Quote("'", escape = Escape.None)),
        annotations = false,
        escapes = true,
        wordPart = "-",
    )
}
