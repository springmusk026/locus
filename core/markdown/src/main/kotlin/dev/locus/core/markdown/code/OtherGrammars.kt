package dev.locus.core.markdown.code

// Languages that share the common words and need only their comments and quotes told apart.

private const val COMMON_WORDS = "abstract and as assert async await bool break case catch class const continue def default defer delete do double else elseif " +
    "elsif end enum export extern false final finally float fn for from func function global goto if implements import in include inline int interface internal " +
    "is let local long loop match mod module mut mutable namespace new nil not null of open operator or override package private protected public raise rec " +
    "repeat require return self static struct super switch then this throw trait true try type typeof union unless until use using val var virtual void when " +
    "where while with yield"

private fun common(extra: String, comments: List<Comment>, quotes: List<Quote>, ignoreCase: Boolean = false, characters: Boolean = false, sigils: Boolean = false, wordPart: String = "", escapes: Boolean = false) =
    Grammar(
        keywords = words(COMMON_WORDS, extra),
        ignoreCase = ignoreCase,
        comments = comments,
        quotes = quotes,
        specials = listOfNotNull(characters(lifetimes = false).takeIf { characters }, ElixirSigil.takeIf { sigils }),
        specialAt = (if (characters) "'" else "") + (if (sigils) "~" else ""),
        escapes = escapes,
        wordPart = wordPart,
    )

private val Hash = Comment("#")
private val MlComment = Comment("(*", "*)", nested = true, unless = ')')
private val HaskellComments = listOf(Comment("{-", "-}", nested = true), Comment("--"))

internal val OtherGrammars: Map<CodeLanguage, Lazy<Grammar>> = mapOf(
    CodeLanguage.LUA to lazy {
        Grammar(
            keywords = words("and break do else elseif end false for function goto if in local nil not or repeat return self then true until while"),
            comments = listOf(Comment("--")),
            quotes = listOf(DoubleQuote, SingleQuote),
            specials = listOf(LuaComment, LuaLong),
            specialAt = "-[",
        )
    },
    CodeLanguage.R to lazy {
        common("FALSE TRUE NULL NA Inf NaN library next", listOf(Hash), listOf("\"", "'").map { Quote(it, lines = true) } + Quote("`", role = null))
    },
    CodeLanguage.HASKELL to lazy {
        common("data deriving instance newtype qualified forall foreign", HaskellComments, listOf(DoubleQuote), characters = true, wordPart = "'")
    },
    CodeLanguage.ELM to lazy {
        common("alias exposing port", HaskellComments, listOf(TripleQuote, DoubleQuote), characters = true, wordPart = "'")
    },
    CodeLanguage.OCAML to lazy {
        common("begin constraint done downto exception external functor inherit initializer lazy method object sig to val", listOf(MlComment), listOf(Quote("\"", lines = true)), characters = true, wordPart = "'")
    },
    CodeLanguage.FSHARP to lazy {
        common(
            "base begin done downto elif exception fun inherit lazy member done to upcast downcast", listOf(Comment("//"), MlComment),
            listOf(TripleQuote, Quote("@\"", "\"", lines = true, escape = Escape.Doubled), Quote("\"", lines = true), Quote("``", escape = Escape.None, role = null)),
            characters = true, wordPart = "'",
        )
    },
    CodeLanguage.ELIXIR to lazy {
        val hole = listOf(Hole("#{", "}"))
        common(
            "alias after cond defmodule defp defmacro defstruct defimpl defprotocol fn quote receive rescue unquote", listOf(Hash),
            listOf(Quote("\"\"\"", lines = true, holes = hole), TripleSingleQuote, Quote("\"", lines = true, holes = hole), SingleQuote), sigils = true, wordPart = "?!",
        )
    },
    // A quote mark in Clojure keeps a form from being run; it opens no string.
    CodeLanguage.CLOJURE to lazy {
        common("defn defn- defmacro defprotocol defrecord fn cond ns recur", listOf(Comment(";")), listOf(Quote("\"", lines = true)), wordPart = "-?!*'", escapes = true)
    },
    CodeLanguage.ZIG to lazy {
        common("anytype comptime errdefer error orelse pub test undefined unreachable usize u8 u16 u32 u64 i8 i16 i32 i64", listOf(Comment("//")), listOf(DoubleQuote), characters = true)
    },
    CodeLanguage.NIM to lazy {
        common("addr block discard distinct echo elif except iterator macro object proc ptr ref template tuple", listOf(Comment("#[", "]#", nested = true), Hash), listOf(TripleQuote, DoubleQuote), characters = true)
    },
    CodeLanguage.JULIA to lazy {
        common("abstract baremodule begin macro nothing primitive quote", listOf(Comment("#=", "=#", nested = true), Hash), listOf(TripleQuote, Quote("\"", lines = true)), characters = true)
    },
    CodeLanguage.SOLIDITY to lazy {
        common("address calldata contract emit event external indexed library mapping memory modifier payable pragma pure returns solidity storage string uint uint256 view", SlashComments, listOf(DoubleQuote, SingleQuote))
    },
    CodeLanguage.BATCH to lazy {
        Grammar(
            keywords = words("call cd copy defined del do echo else endlocal equ errorlevel exist exit for geq goto gtr if in leq lss md mkdir move neq not off on pause popd pushd rd ren rmdir set setlocal shift start title type xcopy"),
            ignoreCase = true,
            comments = listOf("rem ", "@rem ").map { Comment(it, place = Place.LineStart, ignoreCase = true) } + Comment("::", place = Place.LineStart),
            quotes = listOf(Quote("\"", escape = Escape.None)),
            annotations = false,
        )
    },
    CodeLanguage.POWERSHELL to lazy {
        val hole = listOf(Hole("$(", ")"))
        Grammar(
            keywords = words("begin break catch class continue data do dynamicparam else elseif end enum exit filter finally for foreach from function if in param process return switch throw trap try until using while"),
            ignoreCase = true,
            comments = listOf(Comment("<#", "#>"), Comment("#", place = Place.WordStart)),
            quotes = listOf(
                Quote("@\"", "\n\"@", lines = true, escape = Escape.Backtick, holes = hole), Quote("@'", "\n'@", lines = true, escape = Escape.None),
                Quote("\"", lines = true, escape = Escape.Backtick, holes = hole), Quote("'", lines = true, escape = Escape.Doubled),
            ),
            wordStart = "$",
            wordPart = "-",
        )
    },
    CodeLanguage.VISUAL_BASIC to lazy {
        common(
            "boolean byref byval dim each elseif endif friend handles inherits integer me mustinherit next nothing on optional overridable property readonly select set shared shadows string sub to",
            listOf(Comment("'")), listOf(Quote("\"", escape = Escape.Doubled)), ignoreCase = true,
        )
    },
    CodeLanguage.FORTRAN to lazy {
        common(
            "allocatable allocate call character complex contains deallocate dimension endif enddo implicit integer intent logical none parameter pointer print program real result stop subroutine write read",
            listOf(Comment("!")), listOf("\"", "'").map { Quote(it, escape = Escape.Doubled) }, ignoreCase = true,
        )
    },
    // Assemblers differ on `#`: a comment for some, a number's mark on ARM (`#4`), so only a line that starts with it counts.
    CodeLanguage.ASSEMBLY to lazy {
        Grammar(
            keywords = words("add and b bl bx call cmp db dd dw equ extern global int jmp je jne jz jnz ldr lea mov movl movq mul nop or pop push ret section segment str sub svc syscall test xor"),
            ignoreCase = true,
            comments = SlashComments + listOf(Comment(";"), Comment("#", place = Place.LineStart)),
            quotes = listOf(DoubleQuote, SingleQuote),
            wordStart = "%",
        )
    },
)
