package dev.locus.feature.chat

import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalFileView
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.screenshot.OnScreen
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.feature.chat.agents.ExternalChatActions
import dev.locus.feature.chat.agents.ExternalChatHeader
import dev.locus.feature.chat.agents.ExternalChatScreen
import org.junit.Test
import java.io.File

/**
 * A reply's files as one compact list (docs/design/unified-agent-chats.md, "Files in a reply"): one file,
 * three, six folded and opened, files that aren't there, and the coding agents' chat with the six files of
 * an Antigravity reply that used to fill more than a screen.
 */
class ChatFilesScreenshots : ScreenshotTest() {

    private fun kt(path: String, size: Long, changed: Boolean = false) = ChatFile(
        "k:$path", path.substringAfterLast('/'), "/workspace/$path", ChatFile.Status.READY,
        SentFileInfo(path.substringAfterLast('/'), size, "/nonexistent/$path", "text/plain", path), changed = changed,
    )

    private val six = listOf(
        kt("dayledger/app/src/main/kotlin/com/dayledger/app/core/domain/algorithm/CashflowForecast.kt", 1_640, changed = true),
        kt("dayledger/app/src/main/kotlin/com/dayledger/app/core/data/backup/BackupValidation.kt", 4_710, changed = true),
        kt("dayledger/app/src/main/kotlin/com/dayledger/app/core/data/backup/RestorePlan.kt", 4_505, changed = true),
        kt("dayledger/gradle.properties", 288),
        ChatFile(
            "k:apk", "app-debug.apk", "/workspace/dayledger/app/build/outputs/apk/debug/app-debug.apk", ChatFile.Status.READY,
            SentFileInfo("app-debug.apk", 24_012_000, "/nonexistent/app-debug.apk", "application/vnd.android.package-archive", "dayledger/app/build/outputs/apk/debug/app-debug.apk"),
        ),
        kt("dayledger/README.md", 2_300),
    )

    private fun picture(): File {
        val dir = java.nio.file.Files.createTempDirectory("chat-files").toFile().apply { deleteOnExit() }
        return File(dir, "basil-on-the-balcony.png").also { f ->
            val img = java.awt.image.BufferedImage(480, 320, java.awt.image.BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            g.color = java.awt.Color(0x3E, 0x7D, 0x4A)
            g.fillRect(0, 0, 480, 320)
            g.color = java.awt.Color(0xE8, 0xD9, 0xA8)
            g.fillOval(170, 90, 140, 140)
            g.dispose()
            javax.imageio.ImageIO.write(img, "png", f)
        }
    }

    @Test
    fun oneFile() = snap("chat-files-one", heightDp = 240) {
        OnScreen {
            ChatFilesGroup(listOf(ChatItem.SentFile("f1", "garden-app/dist/report.pdf", "The test report, as asked", SentFileInfo("report.pdf", 248_000, "/nonexistent/report.pdf", "application/pdf", "garden-app/dist/report.pdf")).asChatFile()), "one")
        }
    }

    @Test
    fun onePicture() {
        val png = picture()
        snap("chat-files-one-picture", heightDp = 420) {
            OnScreen {
                ChatFilesGroup(listOf(ChatFile("p", png.name, "photos/2026-10/${png.name}", ChatFile.Status.READY, SentFileInfo(png.name, png.length(), png.path, "image/png", "photos/2026-10/${png.name}"))), "pic")
            }
        }
    }

    @Test
    fun threeFiles() {
        val png = picture()
        snap("chat-files-three", heightDp = 640) {
            OnScreen {
                ChatFilesGroup(
                    listOf(
                        six[1],
                        ChatFile("p", png.name, "/root/.gemini/antigravity-cli/brain/1f2e/${png.name}", ChatFile.Status.READY, SentFileInfo(png.name, png.length(), png.path, "image/png", "inbox/agents/c1/linux/1/${png.name}")),
                        six[4],
                    ),
                    "three",
                )
            }
        }
    }

    @Test
    fun sixFolded() = snap("chat-files-six-folded", heightDp = 700) {
        OnScreen { ChatFilesGroup(six, "six") }
    }

    @Test
    fun sixOpen() = snap("chat-files-six-open", heightDp = 1000, steps = listOf(Step.Tap("Show all 6 files"))) {
        OnScreen { ChatFilesGroup(six, "six") }
    }

    /** Gone from the workspace, not found, on the SSH machine, still being looked up: each says so in its row. */
    @Test
    fun notThere() = snap("chat-files-not-there", heightDp = 760) {
        OnScreen {
            ChatFilesGroup(
                listOf(
                    ChatItem.SentFile("g", "notes/lisbon-itinerary-final-v2-with-restaurants-and-tram-times.md", null).asChatFile(),
                    ChatFile("m", "draft.md", "/root/notes/draft.md", ChatFile.Status.MISSING),
                    ChatFile("r", "server.log", "/home/me/garden-app/logs/server.log", ChatFile.Status.REMOTE),
                    ChatFile("l", "coverage.json", "/workspace/garden-app/coverage/coverage.json", ChatFile.Status.LOOKING),
                ),
                "gone",
            )
        }
    }

    /** The owner's case: an Antigravity reply with six files under it, in the coding agents' chat. */
    @Test
    fun agentReply() = snap("chat-files-agent-reply", heightDp = 900) {
        val refs = six.joinToString("\n") { "- [${it.name}](${it.path})" }
        val text = "Backups now validate before restore, and the forecast handles empty months. Files:\n\n$refs"
        val t = ExternalTranscript(
            listOf(
                ExternalItem.User("u0", "Add backup validation and fix the cashflow forecast, then build a debug APK", 0),
                ExternalItem.Agent("a1", text),
            ),
            next = 2,
        )
        val views = six.associate { f -> "agent:${f.path}" to ExternalFileView.Ready(f.name, f.info!!.size, f.info!!.absolutePath, f.info!!.mimeType, f.info!!.relativePath) }
        val changed = mapOf("u0" to six.filter { it.changed }.mapIndexed { i, f -> TrackedChange(i.toLong(), "u0", f.info!!.relativePath, TrackedChange.Kind.MODIFIED, 12, 3, null, binary = false, isDirectory = false, undone = false, canUndo = true) })
        val header = ExternalChatHeader("Backup validation", AgentCatalog.builtIn.first { it.id == "antigravity-acp" }, ExternalWhere.Phone("dayledger"))
        ExternalChatScreen(header, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = t), changed, null, ExternalChatActions(), files = views)
    }
}
