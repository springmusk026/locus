package dev.locus.core.markdown.code

import org.junit.Test
import kotlin.test.assertEquals

/**
 * What each part of a line is taken for. A line's roles are written under it, a letter a character: k keyword, s string,
 * l number or colour, c comment, m annotation and the like, p punctuation, b bracket or mark, t tag, a attribute; `.`
 * for none.
 */
class CodeScannerTest {

    private fun roles(code: String, language: CodeLanguage): String {
        val marks = CharArray(code.length) { if (code[it] == '\n') '\n' else '.' }
        val spans = scanCode(code, language)
        for (i in 0 until spans.size) for (at in spans.start(i) until spans.end(i)) if (marks[at] != '\n') marks[at] = LETTERS[spans.role(i).ordinal]
        return marks.concatToString()
    }

    /** [lines] holds a line of code, then its roles, and so on. */
    private fun check(language: CodeLanguage, vararg lines: String) {
        val (code, expected) = lines.toList().chunked(2).let { pairs -> pairs.joinToString("\n") { it[0] } to pairs.joinToString("\n") { it[1] } }
        val found = roles(code, language)
        fun shown(roles: String) = code.lines().zip(roles.lines()).joinToString("\n") { (a, b) -> "$a\n$b" }
        assertEquals(shown(expected), shown(found), "$language")
    }

    /** The roles of the word or text [part] in [code], where it's all one. */
    private fun roleOf(part: String, code: String, language: CodeLanguage, from: String = part): CodeRole? {
        val at = code.indexOf(part, code.indexOf(from))
        val roles = roles(code, language).substring(at, at + part.length).toSet()
        assertEquals(1, roles.size, "'$part' in $language is $roles")
        return roles.single().let { if (it == '.') null else CodeRole.entries[LETTERS.indexOf(it)] }
    }

    @Test
    fun `a link's hash is part of its string, and the lines after it keep their colours`() = check(
        CodeLanguage.JAVASCRIPT,
        """const NAV_LINKS = [""",
        """kkkkk...........b.b""",
        """  { label: 'Features', href: '#features' },""",
        """..b......p.ssssssssssp.....p.sssssssssss.bp""",
        """]""",
        """b""",
        """return <a href="#top" className="flex items-center gap-2">Top</a>""",
        """kkkkkk.bt.aaaabssssss.aaaaaaaaabsssssssssssssssssssssssssb...bbtb""",
        """const on = true""",
        """kkkkk....b.kkkk""",
    )

    @Test
    fun `a template literal is a string, and what it holds is code`() = check(
        CodeLanguage.TYPESCRIPT,
        """const c = `a ${'$'}{on ? `b ${'$'}{n} '` : 'c'} "d` // e""",
        """kkkkk...b.sssbb.....sssbb.bsss.p.sssbssss.cccc""",
        """`two""",
        """ssss""",
        """lines` + 1""",
        """ssssss.b.l""",
    )

    @Test
    fun `a slash is a division after a value and a regex before one`() = check(
        CodeLanguage.JAVASCRIPT,
        """x = a / b / c; r = /['"/]+\/x/gi.test(s); // it's""",
        """..b..........p...b.sssssssssssssp....b.bp.ccccccc""",
        """y = (a + 1) / 2 / 'z'.length""",
        """..b.b..b.lb...l...sssp......""",
    )

    @Test
    fun `text between tags is text, whatever quotes it holds`() {
        check(
            CodeLanguage.JAVASCRIPT,
            """const a = <p title='x'>don't {b && <i>it's</i>} // no</p>; f('y')""",
            """kkkkk...b.bt.aaaaabsssb......b..bb.btb....bbtbb......bbtbp..bsssb""",
        )
        assertEquals(CodeRole.Text, roleOf("'y'", "<p>don't</p>\n<b>it's</b>\n<script>f('y')</script>", CodeLanguage.HTML))
    }

    @Test
    fun `less than is a comparison after a value, and a type parameter is no tag`() {
        check(CodeLanguage.JAVASCRIPT, "if (a <b) f('x')", "kk.b..b.b..bsssb")
        check(CodeLanguage.TSX, "const f = <T,>(x: T) => 'a'", "kkkkk...b.b.pbb.p..b.bb.sss")
        check(CodeLanguage.TSX, "const f = <T extends K>(x: T) => 'a'", "kkkkk...b.b..kkkkkkk..bb.p..b.bb.sss")
    }

    @Test
    fun `a Rust lifetime is not an open character`() {
        check(CodeLanguage.RUST, """fn f<'a>(x: &'a str) { '\''; 'b'; '\u{1F600}' } // it's""", """kk..bmmbb.p.bmm....b.b.ssssp.sssp.sssssssssss.b.ccccccc""")
        check(CodeLanguage.RUST, """r#"a "b" c"# + "d"""", """ssssssssssss.b.sss""")
    }

    @Test
    fun `preprocessor lines are not comments`() = check(
        CodeLanguage.C,
        "#include <stdio.h> // it's",
        "kkkkkkkk.sssssssss.ccccccc",
        "#error don't do this",
        "kkkkkk..............",
        "char c = '\"'; int x = 0x1F;",
        "kkkk...b.sssp.kkk...b.llllp",
    )

    @Test
    fun `a CSS colour is a value, an id is not, and an address holds no comment`() = check(
        CodeLanguage.SCSS,
        "#add { color: #fff; background: url(http://a.b/c.png); } // it's",
        ".....b.aaaaap.llllp.aaaaaaaaaap....bssssssssssssssssbp.b.ccccccc",
    )

    @Test
    fun `an address in a string holds no comment`() {
        assertEquals(CodeRole.Text, roleOf("\"http://a.b/#c\"", "f(\"http://a.b/#c\") // d", CodeLanguage.KOTLIN))
        assertEquals(CodeRole.Comment, roleOf("// d", "f(\"http://a.b/#c\") // d", CodeLanguage.KOTLIN))
    }

    @Test
    fun `SQL comments start with two dashes, and a doubled quote stays in its string`() = check(
        CodeLanguage.SQL,
        """SELECT a FROM t WHERE b = 'it''s -- x' AND c = 'C:\' AND d = 'it\'s' -- it's""",
        """kkkkkk...kkkk...kkkkk...b.ssssssssssss.kkk...b.sssss.kkk...b.sssssss.ccccccc""",
        "/* 'a */ select 1",
        "cccccccc.kkkkkk.l",
    )

    @Test
    fun `settings files know a comment from a value`() {
        check(
            CodeLanguage.YAML,
            "url: http://a.b/c#d # it's",
            "aaap.....p..........cccccc",
            "- title: Rock 'n roll, don't",
            "b.aaaaap.............p......",
            "  on: ['a # b', 12, true]",
            "..aap.bsssssssp.llp.kkkkb",
        )
        check(CodeLanguage.TOML, "[a.b] # c", "mmmmm.ccc", "x = 'C:\\' # it's", "a.b.sssss.cccccc")
        check(CodeLanguage.INI, "; it's", "cccccc", "path = a#b # c", "aaaa.b.....ccc", "msg = don't", "aaa.b......")
    }

    @Test
    fun `HTML comments, tags, scripts and styles`() = check(
        CodeLanguage.HTML,
        "<!-- it's --><a href='#x' hidden>1 < 2 &amp; 3</a>",
        "cccccccccccccbt.aaaabssss.aaaaaab......lllll..bbtb",
        "<script>const a = '<b>' // c</script><style>b { color: #fff }</style>",
        "bttttttbkkkkk...b.sssss.ccccbbttttttbbtttttb..b.aaaaap.llll.bbbtttttb",
    )

    @Test
    fun `PHP has both comments, and ends in the middle of one`() = check(
        CodeLanguage.PHP,
        "<b class=\"<?= \$x ?>\">it's</b>",
        "bt.aaaaabsmmm....mmsb....bbtb",
        "<?php # it's",
        "mmmmm.cccccc",
        "// it's ?><i>",
        "ccccccccmmbtb",
    )

    @Test
    fun `PHP without its opening tag is PHP`() = check(CodeLanguage.PHP, "\$a = 'b'; // it's", "...b.sssp.ccccccc")

    @Test
    fun `Python's prefixes, and a format's hash`() = check(
        CodeLanguage.PYTHON,
        """s = f"a {d['b']} {{c}} {n:#x}" + rb'\d' # it's""",
        """..b.ssssb.bsssbbsssssssb.p..bs.b.ssssss.cccccc""",
        "@app.route('/')",
        "mmmmmmmmmmbsssb",
        "\"\"\"it's",
        "sssssss",
        "a 'doc'\"\"\"",
        "ssssssssss",
    )

    @Test
    fun `a shell's hash starts a comment only at a word, and a heredoc's text is text`() = check(
        CodeLanguage.SHELL,
        "echo a#b \${#x} \$# don\\'t # it's",
        "kkkk......b..b...........cccccc",
        "cat <<'EOF' | sh",
        "....bbsssss.b...",
        "don't # x",
        "sssssssss",
        "EOF",
        "sss",
        "if x; then",
        "kk..p.kkkk",
    )

    @Test
    fun `nested comments nest where the language has them`() {
        check(CodeLanguage.KOTLIN, "/* /* a */ ' */ val", "ccccccccccccccc.kkk")
        check(CodeLanguage.JAVA, "/* /* a */ int", "cccccccccc.kkk")
    }

    @Test
    fun `strings hold code in every language that allows it`() {
        check(CodeLanguage.KOTLIN, """"a ${'$'}{b["c"]} d" // '""", """sssbb.bsssbbsss.cccc""")
        check(CodeLanguage.SWIFT, """"a \(b("c")) d" // '""", """sssbb.bsssbbsss.cccc""")
        check(CodeLanguage.RUBY, """"a #{b["c"]} d" # '""", """sssbb.bsssbbsss.ccc""")
        check(CodeLanguage.CSHARP, "\$\"a {b[\"c\"]} {{d}}\" // '", "ssssb.bsssbbsssssss.cccc")
    }

    @Test
    fun `a stray quote costs its own line, never the next`() {
        val after = "if (a) { return 1 } // done"
        val oneLine = listOf(
            CodeLanguage.C, CodeLanguage.CPP, CodeLanguage.CSHARP, CodeLanguage.DART, CodeLanguage.GO, CodeLanguage.GROOVY, CodeLanguage.JAVA,
            CodeLanguage.JAVASCRIPT, CodeLanguage.JSON, CodeLanguage.KOTLIN, CodeLanguage.PYTHON, CodeLanguage.SCALA, CodeLanguage.SWIFT,
            CodeLanguage.TYPESCRIPT, CodeLanguage.TSX, CodeLanguage.CONSOLE, CodeLanguage.LUA, CodeLanguage.TOML, CodeLanguage.CSS,
        )
        val strays = listOf("x = \"", "x = 'a", "x = \"\${b", "x = \"a \${\"b", "x = f\"{", "/ ' [", "x = \"\\(")
        oneLine.forEach { language ->
            val alone = roles(after, language)
            strays.forEach { stray -> assertEquals(alone, roles("$stray\n$after", language).substringAfter('\n'), "$language after $stray") }
        }
    }

    @Test
    fun `a member may be called as a keyword`() {
        assertEquals(null, roleOf("default", "promise.default()", CodeLanguage.JAVASCRIPT))
        assertEquals(CodeRole.Keyword, roleOf("class", "Foo.class", CodeLanguage.JAVA))
    }

    @Test
    fun `a diff is coloured by its lines`() = check(
        CodeLanguage.DIFF,
        "+++ b/x", "ccccccc", "@@ -1 +1 @@", "bbbbbbbbbbb", "-it's", "ppppp", "+its", "ssss", " same", ".....",
    )

    /** [lines], and then a line that must have the colours it has alone: nothing before it is still open. */
    private fun checkThenAfter(language: CodeLanguage, after: String, vararg lines: String) =
        check(language, *lines, after, roles(after, language))

    /** After each of [codes], [after] has the colours it has alone. */
    private fun checkAfter(language: CodeLanguage, after: String, vararg codes: String) {
        val alone = roles(after, language)
        codes.forEach { code -> assertEquals(alone, roles("$code\n$after", language).takeLast(after.length), "$language after $code") }
    }

    @Test
    fun `comments among a tag's attributes are comments`() {
        checkThenAfter(
            CodeLanguage.TSX, SCRIPT,
            "const a = <p>",
            "kkkkk...b.btb",
            "<Input // don't, or a > b",
            "bttttt.cccccccccccccccccc",
            "  a={b} /* it's; <b> */ c",
            "..abb.b.ccccccccccccccc.a",
            "/> don't</p>",
            "bb......bbtb",
        )
        checkAfter(CodeLanguage.JAVASCRIPT, SCRIPT, "<button\n  // save, then close\n  onClick={go}\n>Save</button>", "<a b=\"//\" c='/*'>x</a>")
    }

    @Test
    fun `a style in Android's resources is no stylesheet, one in an SVG is`() {
        check(
            CodeLanguage.XML,
            "<?xml version='1.0'?>",
            "mmmmmmmmmmmmmmmmmmmmm",
            "<resources><style name=\"A\">",
            "btttttttttbbttttt.aaaabsssb",
            "<!-- Don't dim -->",
            "cccccccccccccccccc",
            "<item name=\"b\">@color/bg</item></style></resources>",
            "btttt.aaaabsssb.........bbttttbbbtttttbbbtttttttttb",
        )
        check(CodeLanguage.XML, "<svg><style>b { color: #fff }</style></svg>", "btttbbtttttb..b.aaaaap.llll.bbbtttttbbbtttb")
    }

    @Test
    fun `a type parameter of any length is no tag, and an element whose text starts with a bracket is one`() {
        checkThenAfter(CodeLanguage.TSX, SCRIPT, "type Setter = <TValue>(value: TValue) => void", "kkkk........b.b......bb.....p.......b.bb.kkkk")
        checkAfter(
            CodeLanguage.TSX, SCRIPT,
            "interface Api {\n  <TData>(url: string): TData\n  <TData>(): TData;\n  <TData>({ url }: Options): TData\n}",
            "type F = <TValue>(\n  value: TValue,\n) => void",
            "type F = { on: <TEvent>(event?: TEvent, ...rest: TEvent[]) => void }",
            "type F = <TValue = unknown>(value: TValue) => void",
            "const f = <const T,>(x: T) => x",
            "const a = <Label>(note: optional)</Label>",
            "const a = <Label>(not needed)</Label>",
            "const a = <Label>({count})</Label>",
        )
        assertEquals(CodeRole.Tag, roleOf("Label", "const a = <Label>(note: optional)</Label>", CodeLanguage.TSX))
        assertEquals(CodeRole.Tag, roleOf("Label", "const a = <Label>({count})</Label>", CodeLanguage.TSX))
    }

    @Test
    fun `less than right after a name that is also a keyword starts no tag`() {
        checkThenAfter(CodeLanguage.TSX, SCRIPT, "await get<User>('/api')", "kkkkk.kkkb....bbssssssb")
        checkAfter(CodeLanguage.TSX, SCRIPT, "class A { set<User>(x: User) {} }", "export default function<T>(x: T) {}", "if (from<to) {}", "new Map<string, type<User>>()")
        assertEquals(CodeRole.Tag, roleOf("div", "return<div>it's</div>", CodeLanguage.JAVASCRIPT))
    }

    @Test
    fun `a tag's type arguments belong to the tag`() {
        checkThenAfter(
            CodeLanguage.TSX, SCRIPT,
            "const a = <div>",
            "kkkkk...b.btttb",
            "<Table<User> rows={rows} render={r => 'x'} />",
            "btttttb....b.aaaabb....b.aaaaaabb..bb.sssb.bb",
            "<p>don't</p></div>",
            "btb.....bbtbbbtttb",
        )
        checkAfter(CodeLanguage.TSX, SCRIPT, "a = <Pick<Map<string, { a: '>' }>, (x: A) => B> b='c'>it's</Pick>", "a = <Pick<\n  User\n>>it's</Pick>")
    }

    @Test
    fun `Svelte's blocks end, whatever follows on their line`() {
        check(
            CodeLanguage.SVELTE,
            "<p>{#if user}<b>Hi</b>{:else}don't{/if}</p>",
            "btbbkkk.....bbtb..bbtbbkkkkkb.....bkkkbbbtb",
            "<ul>{#each items as i}<li>{i}</li>{/each}</ul><b class=\"x\">{@html a}</b>",
            "bttbbkkkkk.......kk..bbttbb.bbbttbbkkkkkbbbttbbt.aaaaabsssbbkkkkk..bbbtb",
        )
    }

    @Test
    fun `Perl's documentation starts in the first column`() = check(
        CodeLanguage.PERL,
        "my \$total",
        "kk.......",
        "    = \$a + 1;",
        "....b....b.lp",
        "=pod",
        "cccc",
        "it's",
        "cccc",
        "=cut",
        "cccc",
        "my \$b",
        "kk...",
    )

    @Test
    fun `an apostrophe in a quoted parameter is text, and a case's bracket doesn't end its command`() {
        checkThenAfter(CodeLanguage.SHELL, "name=\"x\" # it's", "echo \"\${1:-can't}\"", "kkkk.sbblpb.....bs")
        checkAfter(
            CodeLanguage.SHELL, "name=\"x\" # it's",
            "a=\"\${v%'}\"",
            "a=\"\${v:-\"it's\"}\"",
            "a=\"\${v:-\$(cut -d '}' \"b\")}\"",
            "a=\"\$(case \$1 in\n  a) echo \"it's\";;\n  (b) echo 'c';;\nesac)\"",
            "a=\"\$(echo case)\"",
            "a=\${v:-'}'}",
        )
    }

    @Test
    fun `a comma in YAML comes before a string only in brackets`() {
        val after = "key: 'value' # it's"
        checkThenAfter(CodeLanguage.YAML, after, "- name: Say, 'tis fine", "b.aaaap....p..........")
        checkAfter(CodeLanguage.YAML, after, "note: Say yes, \"no", "a: >\n  Well, 'tis", "a: really? 'tis - 'twas", "a: b [ c, 'tis", "a: [b, 'c']\nd: e, 'tis")
        check(CodeLanguage.YAML, "a: [", "ap.b", "  b, 'c', {d: 1, \"e\": 2}]", "...p.sssp.b.p.lp.sssp.lbb")
    }

    @Test
    fun `a YAML block is plain text until a line stands as far out as its key`() {
        val after = "key: 'value' # it's"
        checkAfter(
            CodeLanguage.YAML,
            after,
            "a: |\n  'tis",
            "a: >\n  \"no\n\n  yes",
            "a: |-  # it's\n  'tis\n",
            "a: >2+\n   'tis",
            "a: |\r\n  'tis\r",
            "- |\n 'tis",
            "- a: b\n  c: |\n    'tis",
            "a: !Sub &b |\n  'tis",
            "- !Sub |\n  'tis",
            "a:\n  b: |\n    'tis\n  c: d",
        )
        check(
            CodeLanguage.YAML,
            "- run: |+ # it's", "b.aaap.bb.cccccc",
            "    'echo: [ # 1", "................",
            "", "",
            "    \"on", ".......",
            "  if: 'on'", "..aap.ssss",
        )
        // No block: more text after the mark, a mark inside brackets, and one in the middle of a text.
        check(CodeLanguage.YAML, "a: | b", "ap.b..", "  'c'", "..sss", "a: [b, >", "ap.b.p.b", "  'c']", "..sssb", "a: b |", "ap...b", "  'c'", "..sss")
    }

    @Test
    fun `a regex may be an argument without brackets`() {
        check(CodeLanguage.PERL, "split /\"/, \$line; \$a /2; # '", "......sssp......p.....lp.ccc")
        checkAfter(CodeLanguage.RUBY, "a = \"b\" # it's", "line.gsub /\"/, ''", "expect(x).to match /it's/", "a / b / 'c'.size", "~/'/", "@a /2")
        checkAfter(CodeLanguage.COFFEESCRIPT, "a = \"b\" # it's", "s.replace /\"/g, ''")
        checkAfter(CodeLanguage.ELIXIR, "a = \"b\" # it's", "~r/\"/", "~r{\"}i", "~s(it's \")", "~H\"\"\"\n<a b=\"c\">it's</a>\n\"\"\"", "~D[2026-12-26]", "~w(a ' b)a")
    }

    @Test
    fun `MySQL's hash starts a comment`() {
        check(CodeLanguage.SQL, "# don't run this", "cccccccccccccccc", "#don't", "cccccc", "select a # it's", "kkkkkk...cccccc", "from #temp", "kkkk......")
    }

    private companion object {
        /** A line whose colours turn around when anything before it is still open. */
        const val SCRIPT = "const a = 'x' // it's"

        /** By [CodeRole]'s order. */
        const val LETTERS = "kslcmpbta"
    }
}
