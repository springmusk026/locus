package dev.locus.feature.workspace.preview

import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.markdown.code.CodeLanguage
import dev.locus.core.markdown.files.PreviewKind
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Runs on Robolectric for the module's English strings (the language label, the web notice). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PreviewParsingTest {
    private val res: Resources get() = ApplicationProvider.getApplicationContext<Context>().resources

    @Test
    fun `kinds come from the extension`() {
        assertEquals(PreviewKind.Pdf, previewKindFor("docs/Report.PDF"))
        assertEquals(PreviewKind.Image, previewKindFor("a.heic"))
        assertEquals(PreviewKind.Markdown, previewKindFor("README.md"))
        assertEquals(PreviewKind.Web, previewKindFor("index.html"))
        assertEquals(PreviewKind.Web, previewKindFor("logo.svg"))
        assertEquals(PreviewKind.Table, previewKindFor("data.tsv"))
        assertEquals(PreviewKind.Json, previewKindFor("package.json"))
        assertEquals(PreviewKind.Code, previewKindFor("main.py"))
        assertEquals(PreviewKind.Code, previewKindFor("app.ts"))
        assertEquals(PreviewKind.Video, previewKindFor("clip.mp4"))
        assertEquals(PreviewKind.Audio, previewKindFor("song.mp3"))
        assertEquals(PreviewKind.Binary, previewKindFor("bundle.zip"))
        assertEquals(PreviewKind.Binary, previewKindFor("app.apk"))
        assertEquals(PreviewKind.Text, previewKindFor("notes"))
        assertEquals(PreviewKind.Text, previewKindFor("server.log"))
    }

    @Test
    fun `syntax by name and extension`() {
        assertEquals(CodeLanguage.PYTHON, syntaxFor("x/y/script.py"))
        assertEquals(CodeLanguage.DOCKERFILE, syntaxFor("Dockerfile"))
        assertEquals(CodeLanguage.JSON, syntaxFor("a.json"))
        assertEquals(CodeLanguage.YAML, syntaxFor("config.yaml"))
        assertNull(syntaxFor("notes.txt"))
        assertEquals("Python", languageLabel("main.py").asString(res))
        assertEquals("JSON", languageLabel("a.json").asString(res))
        assertEquals("Gradle", languageLabel("build.gradle").asString(res))
        assertEquals("YAML", languageLabel("a.yml").asString(res))
        assertEquals("SVG", languageLabel("a.svg").asString(res))
        assertEquals("Text", languageLabel("notes.txt").asString(res))
        assertEquals("Text", languageLabel("notes").asString(res))
    }

    @Test
    fun `csv handles quotes, doubled quotes and newlines in cells`() {
        val t = parseTable("name,note\n\"Smith, J\",\"said \"\"hi\"\"\nthen left\"\r\nB,2\n\n", ',')
        assertEquals(listOf("name", "note"), t.rows[0])
        assertEquals(listOf("Smith, J", "said \"hi\"\nthen left"), t.rows[1])
        assertEquals(listOf("B", "2"), t.rows[2])
        assertEquals(3, t.totalRows)
        assertEquals(2, t.totalCols)
    }

    @Test
    fun `tsv ignores quotes`() {
        val t = parseTable("a\tb\n\"x\ty", '\t')
        assertEquals(listOf("\"x", "y"), t.rows[1])
    }

    @Test
    fun `a page that loads from the web says what is missing and where to see it whole`() {
        assertEquals(
            "Styles from the web are blocked here, so the page may look plain.",
            webNotice("<link rel=\"stylesheet\" href=\"https://cdn.example.com/site.css\"><h1>Hi</h1>")?.asString(res),
        )
        assertNull(webNotice("<style>h1{color:red}</style><h1>Hi</h1>"))
    }

    @Test
    fun `the offline preview loads its own document and blocks the network`() {
        kotlin.test.assertTrue(previewAllows("data"))
        kotlin.test.assertTrue(previewAllows("about"))
        kotlin.test.assertFalse(previewAllows("https"))
        kotlin.test.assertFalse(previewAllows("http"))
        kotlin.test.assertFalse(previewAllows("file"))
        kotlin.test.assertFalse(previewAllows("content"))
        kotlin.test.assertFalse(previewAllows(null))
    }
}
