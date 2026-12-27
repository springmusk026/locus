package dev.locus.core.markdown.code

// Data, settings, styles and queries.

internal val JsonGrammar by lazy {
    Grammar(
        keywords = words("true false null NaN Infinity"),
        comments = SlashComments,
        quotes = listOf(DoubleQuote, SingleQuote),
        annotations = false,
    )
}

/** No `//` here: in plain CSS it isn't a comment. */
internal val CssGrammar by lazy { css(listOf(Comment("/*", "*/")), emptyList()) }

internal val ScssGrammar by lazy { css(SlashComments, listOf(Hole("#{", "}"))) }

private fun css(comments: List<Comment>, holes: List<Hole>) = Grammar(
    keywords = words("!important !default !global important from to and not only or"),
    comments = comments,
    quotes = listOf(Quote("\"", holes = holes), Quote("'", holes = holes)),
    specials = listOf(HexColour),
    specialAt = "#",
    wordRule = CssWord,
    wordStart = "-$!",
    wordPart = "-",
    numberPart = "%",
)

/** YAML's `#` needs a space before it, and a quote opens a string only where a value starts: most values are prose. */
internal val YamlGrammar by lazy {
    Grammar(
        keywords = words("true false null yes no on off True False Null Yes No On Off TRUE FALSE NULL"),
        comments = listOf(Comment("#", place = Place.WordStart)),
        quotes = listOf(Quote("\"", lines = true), Quote("'", lines = true, escape = Escape.Doubled)),
        quoteStarts = ::startsYamlValue,
        specials = listOf(YamlBracket, YamlBlock),
        specialAt = "[]{}|>",
        wordRule = keys(":", spaced = true, lists = true),
        annotations = false,
        wordPart = "-",
        punctuation = ",:",
        marks = "[]{}-|>&*",
    )
}

internal val TomlGrammar by lazy {
    Grammar(
        keywords = words("true false inf nan"),
        comments = listOf(Comment("#")),
        quotes = listOf(TripleQuote, Quote("'''", lines = true, escape = Escape.None), DoubleQuote, Quote("'", escape = Escape.None)),
        specials = listOf(Section),
        specialAt = "[",
        wordRule = keys("="),
        annotations = false,
        wordPart = "-",
        punctuation = ",.:",
        marks = "[]{}=",
    )
}

private val SettingsQuotes = listOf(DoubleQuote, Quote("'", escape = Escape.None))

/** Every tool reads these its own way; the marks are comments where all agree. */
internal val IniGrammar by lazy {
    Grammar(
        keywords = words("true false yes no on off null none"),
        ignoreCase = true,
        comments = listOf(Comment("#", place = Place.WordStart), Comment(";", place = Place.WordStart), Comment("!", place = Place.LineStart)),
        quotes = SettingsQuotes,
        quoteStarts = after("=:,"),
        specials = listOf(Section),
        specialAt = "[",
        wordRule = keys("=:"),
        annotations = false,
        wordPart = "-",
        punctuation = ",:;",
        marks = "[]{}=",
    )
}

internal val EnvGrammar by lazy {
    Grammar(
        keywords = words("export true false"),
        comments = listOf(Comment("#", place = Place.WordStart)),
        quotes = listOf(Quote("\"", holes = DollarHole), Quote("'", escape = Escape.None)),
        quoteStarts = after("="),
        wordRule = keys("="),
        annotations = false,
        punctuation = "",
        marks = "=",
    )
}

internal val HclGrammar by lazy {
    Grammar(
        keywords = words("true false null for in if else endif endfor resource data variable output locals module provider terraform moved import"),
        comments = SlashComments + Comment("#"),
        quotes = listOf(Quote("\"", holes = DollarHole + Hole("%{", "}"))),
        specials = listOf(heredoc()),
        specialAt = "<",
        annotations = false,
        wordPart = "-",
    )
}

/** SQL's `--`, and MySQL's `#`, told from a name (`#temp`) and an operator (`#>`) by where it stands; a string holds a quote by doubling it. `$$` bodies are read as the SQL they hold. */
internal val SqlGrammar by lazy {
    Grammar(
        keywords = words(
            "add all alter analyze and any as asc begin between bigint boolean by cascade case cast char check collate column commit constraint create cross " +
                "current_date current_timestamp database date datetime decimal declare default delete desc distinct do double drop else elseif end except " +
                "exists explain false fetch float for foreign from full function grant group having if ilike in index inner insert int integer intersect " +
                "interval into is join json jsonb key language left like limit loop materialized merge natural not null numeric offset on or order outer over " +
                "partition primary procedure real recursive references replace return returning returns revoke right rollback row rows schema select " +
                "serial set smallint table temporary text then time timestamp to transaction trigger true truncate union unique update using uuid values " +
                "varchar view when where while window with without",
        ),
        ignoreCase = true,
        comments = listOf(Comment("--"), Comment("/*", "*/", nested = true), Comment("#", place = Place.FirstColumn), Comment("# ", place = Place.WordStart)),
        quotes = listOf("'", "\"", "`").map { Quote(it, lines = it == "'", escape = Escape.Sql) },
        wordPart = "$",
    )
}

internal val GraphQlGrammar by lazy {
    Grammar(
        keywords = words(
            "directive enum extend false fragment implements input interface mutation null on query repeatable scalar schema subscription true type union",
        ),
        comments = listOf(Comment("#")),
        quotes = listOf(TripleQuote, DoubleQuote),
    )
}

internal val ProtoGrammar by lazy {
    Grammar(
        keywords = words(
            "bool bytes double enum extend extensions false fixed32 fixed64 float import int32 int64 map max message oneof option optional package public " +
                "repeated required reserved returns rpc service sfixed32 sfixed64 sint32 sint64 stream string syntax to true uint32 uint64 weak",
        ),
        comments = SlashComments,
        quotes = listOf(DoubleQuote, SingleQuote),
    )
}

internal val CMakeGrammar by lazy {
    Grammar(
        keywords = words(
            "add_custom_command add_custom_target add_executable add_library add_subdirectory and break cmake_minimum_required configure_file continue " +
                "defined else elseif endforeach endfunction endif endmacro endwhile execute_process exists file find_library find_package foreach function " +
                "if include install list macro matches message not off on option or project return set set_target_properties strequal string " +
                "target_compile_definitions target_compile_options target_include_directories target_link_libraries target_sources true false unset while",
        ),
        ignoreCase = true,
        comments = listOf(Comment("#[[", "]]"), Comment("#")),
        quotes = listOf(Quote("\"", lines = true, holes = DollarHole)),
        annotations = false,
        escapes = true,
    )
}
