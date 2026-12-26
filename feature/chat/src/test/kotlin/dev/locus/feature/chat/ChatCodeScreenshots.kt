package dev.locus.feature.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.screenshot.ScreenshotTest
import org.junit.Test

/** Code blocks as a reply shows them, in languages whose comments and strings differ. */
class ChatCodeScreenshots : ScreenshotTest() {
    private val blocks = listOf(
        "jsx" to """
            <a href="#top" className="nav">Don't miss it</a>
            const greeting = `Hi ${'$'}{user?.name ?? 'you'}`
        """,
        "css" to """
            /* The header's link */
            .nav a:hover { color: #1a7f5a; width: 50%; }
            .hero { background: url(https://example.com/a.png); }
        """,
        "python" to """
            @app.get("/items/{id}")
            async def item(id: int) -> dict:
                return {"title": f"Item #{id}"}  # it's cached
        """,
        "html" to """
            <!-- Don't cache -->
            <p class="note">It's 5 &gt; 3</p>
            <script>const n = 1_000 // big</script>
        """,
        "yaml" to """
            name: Don't stop  # a comment
            url: https://example.com/#top
            on: [push, 'pull_request', true]
        """,
        "sh" to """
            git commit -m "It's ${'$'}(date +%F)" # today
        """,
        "diff" to """
            @@ -1,2 +1,2 @@
            -const color = '#fff'
            +const color = '#000'
        """,
    )

    @Test
    fun codeBlocks() = snap("chat-code-blocks", heightDp = 1300) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(Spacing.lg)) {
                blocks.forEach { (language, code) -> LocusCodeCard(code.trimIndent().trim(), language, LocusType.code) }
            }
        }
    }
}
