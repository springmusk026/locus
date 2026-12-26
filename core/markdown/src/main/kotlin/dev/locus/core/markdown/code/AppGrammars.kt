package dev.locus.core.markdown.code

// Languages that are compiled, most of them after C: `//` and `/* */`, and quotes that end with their line.

internal val SlashComments = listOf(Comment("//"), Comment("/*", "*/"))
internal val NestedSlashComments = listOf(Comment("//"), Comment("/*", "*/", nested = true))

internal val DoubleQuote = Quote("\"")
internal val SingleQuote = Quote("'")

/** `"""`, over lines. */
internal val TripleQuote = Quote("\"\"\"", lines = true)
internal val TripleSingleQuote = Quote("'''", lines = true)

/** `${…}`. */
internal val DollarHole = listOf(Hole("\${", "}"))

private const val C_WORDS = "auto break case char const continue default do double else enum extern float for goto if inline int long register " +
    "restrict return short signed sizeof static struct switch typedef union unsigned void volatile while bool true false _Bool _Atomic"

internal val CGrammar by lazy {
    Grammar(
        keywords = words(C_WORDS),
        comments = SlashComments,
        quotes = listOf(DoubleQuote, SingleQuote),
        specials = listOf(Preprocessor),
        specialAt = "#",
        numberPart = "'",
    )
}

internal val CppGrammar by lazy {
    Grammar(
        keywords = words(
            C_WORDS,
            "asm catch class concept consteval constexpr constinit const_cast co_await co_return co_yield decltype delete dynamic_cast explicit export " +
                "final friend mutable namespace new noexcept nullptr operator override private protected public reinterpret_cast requires " +
                "static_assert static_cast template this throw try typeid typename using virtual wchar_t",
        ),
        comments = SlashComments,
        quotes = listOf(DoubleQuote, SingleQuote),
        specials = listOf(Preprocessor),
        specialAt = "#",
        wordRule = CppRaw,
        numberPart = "'",
    )
}

internal val CSharpGrammar by lazy {
    val hole = listOf(Hole("{", "}", literalTwice = true))
    Grammar(
        keywords = words(
            "abstract as async await base bool break byte case catch char checked class const continue decimal default delegate do double else enum event " +
                "explicit extern false finally fixed float for foreach get goto if implicit in init int interface internal is lock long namespace new null " +
                "object operator out override params private protected public readonly record ref return sbyte sealed set short sizeof stackalloc static " +
                "string struct switch this throw true try typeof uint ulong unchecked unsafe ushort using var virtual void volatile when where while with yield",
        ),
        comments = SlashComments,
        quotes = listOf(
            Quote("$\"\"\"", "\"\"\"", lines = true, escape = Escape.None, holes = hole),
            Quote("\"\"\"", lines = true, escape = Escape.None),
            Quote("$@\"", "\"", lines = true, escape = Escape.Doubled, holes = hole),
            Quote("@$\"", "\"", lines = true, escape = Escape.Doubled, holes = hole),
            Quote("@\"", "\"", lines = true, escape = Escape.Doubled),
            Quote("$\"", "\"", holes = hole),
            DoubleQuote, SingleQuote,
        ),
        specials = listOf(Preprocessor),
        specialAt = "#",
    )
}

internal val DartGrammar by lazy {
    Grammar(
        keywords = words(
            "abstract as assert async await base break case catch class const continue covariant default deferred do dynamic else enum export extends " +
                "extension external factory false final finally for get if implements import in interface is late library mixin new null on operator part " +
                "required rethrow return sealed set show static super switch sync this throw true try typedef var void when with while yield",
        ),
        comments = NestedSlashComments,
        quotes = listOf("\"\"\"", "'''").map { Quote(it, lines = true, holes = DollarHole) } + listOf("\"", "'").map { Quote(it, holes = DollarHole) },
        prefixed = mapOf(
            "r" to listOf("\"\"\"", "'''").map { Quote(it, lines = true, escape = Escape.None) } + listOf("\"", "'").map { Quote(it, escape = Escape.None) },
        ),
    )
}

internal val GoGrammar by lazy {
    Grammar(
        keywords = words(
            "any break case chan const continue default defer else fallthrough false for func go goto if import interface iota map nil package range " +
                "return select struct switch true type var",
        ),
        comments = SlashComments,
        quotes = listOf(DoubleQuote, SingleQuote, Quote("`", lines = true, escape = Escape.None)),
    )
}

private const val JAVA_WORDS = "abstract assert boolean break byte case catch char class const continue default do double else enum extends final finally " +
    "float for goto if implements import instanceof int interface long native new null package private protected public return short static strictfp super " +
    "switch synchronized this throw throws transient try void volatile while true false"

internal val JavaGrammar by lazy {
    Grammar(
        keywords = words(JAVA_WORDS, "non-sealed permits record sealed var yield"),
        comments = SlashComments,
        quotes = listOf(TripleQuote, DoubleQuote, SingleQuote),
    )
}

internal val GroovyGrammar by lazy {
    Grammar(
        keywords = words(JAVA_WORDS, "as def in trait var"),
        comments = SlashComments,
        quotes = listOf(Quote("\"\"\"", lines = true, holes = DollarHole), TripleSingleQuote, Quote("\"", holes = DollarHole), SingleQuote),
        specials = listOf(RegexLiteral),
        specialAt = "/",
    )
}

internal val KotlinGrammar by lazy {
    Grammar(
        keywords = words(
            "abstract actual annotation as break by catch class companion const constructor continue crossinline data delegate do dynamic else enum expect " +
                "external false final finally for fun get if import in infix init inline inner interface internal is lateinit native noinline null object " +
                "open operator out override package private protected public reified return sealed set super suspend tailrec this throw true try typealias " +
                "typeof val value var vararg when where while yield",
        ),
        comments = NestedSlashComments,
        quotes = listOf(
            Quote("\"\"\"", lines = true, escape = Escape.None, holes = DollarHole),
            Quote("\"", holes = DollarHole),
            SingleQuote,
            // A test's name in backticks may hold an apostrophe.
            Quote("`", escape = Escape.None, role = null),
        ),
    )
}

internal val RustGrammar by lazy {
    Grammar(
        keywords = words(
            "abstract as async await become box break const continue crate do dyn else enum extern false final fn for if impl in let loop macro match mod " +
                "move mut override priv pub ref return Self self static struct super trait true try type typeof union unsafe unsized use virtual where " +
                "while yield",
        ),
        comments = NestedSlashComments,
        // Rust's strings go on over a line break.
        quotes = listOf(Quote("\"", lines = true)),
        prefixed = mapOf("b" to listOf(Quote("\"", lines = true), SingleQuote), "c" to listOf(Quote("\"", lines = true))),
        specials = listOf(characters(lifetimes = true), BracketAttribute),
        specialAt = "'#",
        wordRule = RustRaw,
    )
}

internal val ScalaGrammar by lazy {
    val interpolated = listOf(Quote("\"\"\"", lines = true, escape = Escape.None, holes = DollarHole), Quote("\"", holes = DollarHole))
    Grammar(
        keywords = words(
            "abstract case catch class def do else enum export extends extension false final finally for forSome given if implicit import inline lazy match " +
                "new null object opaque open override package private protected return sealed super then this throw trait transparent true try type using " +
                "val var while with yield",
        ),
        comments = NestedSlashComments,
        quotes = listOf(Quote("\"\"\"", lines = true, escape = Escape.None), DoubleQuote, Quote("`", escape = Escape.None, role = null)),
        prefixed = mapOf("s" to interpolated, "f" to interpolated, "raw" to interpolated),
        specials = listOf(characters(lifetimes = false)),
        specialAt = "'",
    )
}

internal val SwiftGrammar by lazy {
    val hole = listOf(Hole("\\(", ")"))
    Grammar(
        keywords = words(
            "Any Protocol Self Type actor any as associatedtype associativity async await break case catch class continue convenience default defer deinit " +
                "didSet do dynamic else enum extension fallthrough false fileprivate final for func get guard if import in indirect infix init inout " +
                "internal is lazy left let mutating nil none nonisolated nonmutating open operator optional override postfix precedence precedencegroup " +
                "prefix private protocol public repeat required rethrows return right self set some static struct subscript super switch throw throws true " +
                "try typealias unowned var weak where while willSet",
        ),
        comments = NestedSlashComments,
        quotes = listOf(Quote("\"\"\"", lines = true, holes = hole), Quote("\"", holes = hole), Quote("`", escape = Escape.None, role = null)),
        specials = listOf(SwiftRaw, HashWord),
        specialAt = "#",
    )
}
