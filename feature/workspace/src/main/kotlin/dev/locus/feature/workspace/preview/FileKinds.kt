package dev.locus.feature.workspace.preview

import android.webkit.MimeTypeMap
import dev.locus.core.designsystem.UiText
import dev.locus.feature.workspace.R
import dev.locus.core.markdown.code.CodeLanguage
import dev.locus.core.markdown.files.PreviewKind
import dev.locus.core.markdown.files.basePreviewKind
import dev.locus.core.markdown.files.extensionOf

/**
 * How the Workspace viewer shows [name]: the shared table ([basePreviewKind], also used by the chat's
 * file cards to route Open), with unlisted names that have a highlighter shown as Code.
 */
fun previewKindFor(name: String): PreviewKind = basePreviewKind(name).let { kind ->
    if (kind == PreviewKind.Text && syntaxFor(name) != null) PreviewKind.Code else kind
}

/** The language a file is coloured in, or null to show it plain. */
fun syntaxFor(name: String): CodeLanguage? = CodeLanguage.forFile(name)

/** A readable language name for the status line: the language's own name, or "Text" for plain text. */
fun languageLabel(name: String): UiText {
    val ext = extensionOf(name)
    val language = syntaxFor(name)?.label
    return when {
        ext == "gradle" -> UiText.Plain("Gradle")
        language != null -> UiText.Plain(language)
        ext in setOf("", "txt", "text") -> UiText.Res(R.string.workspace_preview_language_text)
        ext == "md" || ext == "markdown" -> UiText.Plain("Markdown")
        else -> UiText.Plain(ext.uppercase())
    }
}

/** MIME type for Share / Open with. Falls back to text/plain for text kinds and octet-stream otherwise. */
fun mimeTypeFor(name: String, kind: PreviewKind = previewKindFor(name)): String {
    val ext = extensionOf(name)
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
    return when (kind) {
        PreviewKind.Markdown -> "text/markdown"
        PreviewKind.Json -> "application/json"
        PreviewKind.Table -> if (ext == "tsv") "text/tab-separated-values" else "text/csv"
        PreviewKind.Web -> "text/html"
        PreviewKind.Code, PreviewKind.Text -> "text/plain"
        PreviewKind.Pdf -> "application/pdf"
        PreviewKind.Image -> "image/*"
        PreviewKind.Audio -> "audio/*"
        PreviewKind.Video -> "video/*"
        PreviewKind.Binary -> if (ext == "apk") "application/vnd.android.package-archive" else "application/octet-stream"
    }
}
