package dev.locus.core.integrations

import dev.locus.core.agent.SecretScrubber
import dev.locus.core.agent.ToolException
import dev.locus.core.integrations.publish.PublishPage
import java.io.File

/**
 * What keeps secrets out of a deploy (docs/design/cloudflare-deploy.md, "Secret guard"; #462). Every folder
 * the deploy tools and Publish upload goes through [collectSiteFiles], which calls [checkName] for each file
 * and [checkContent] once the walk is done, so nothing is sent when one file fails.
 *
 * The errors name the file (and line) and say what to do; they never quote the secret.
 */
internal object SiteSafety {
    /** Text files up to this size are read and scanned; bigger ones (videos, big bundles) are not. */
    const val MAX_SCAN_BYTES = 2L * 1024 * 1024

    /** Exact names (case-insensitive) of files that hold credentials. */
    private val SECRET_NAMES = setOf(
        ".env", ".npmrc", ".netrc", "_netrc", ".pypirc", ".git-credentials", "credentials.json",
        "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519",
        // Public halves: not secret, but never site content. They sit next to the private key they pair
        // with, and a public key names its owner (GitHub lists every user's keys), so they're refused too.
        "id_rsa.pub", "id_dsa.pub", "id_ecdsa.pub", "id_ed25519.pub",
    )

    /** Extensions of key, certificate-key and password-store files. */
    private val SECRET_EXTENSIONS = setOf("pem", "key", "p12", "pfx", "jks", "keystore", "kdbx")

    /**
     * Key shapes a whole file is scanned for: [SecretScrubber.TOKEN_SHAPES], less the ones a normal site holds.
     * - Google API keys (`AIza…`) are left out: Maps and Firebase keys are browser keys, made to ship in a page.
     * - JWTs count only with `"role":"service_role"` (see [isSecretJwt]): Supabase's anon key is a JWT a site
     *   is meant to carry, its service-role key is not.
     * - The kebab-case shapes in [NEEDS_RANDOM] count only when they look random (see [looksRandom]):
     *   `sk-…`, `pk-…` and `xapp-…` also match CSS class names in minified bundles (SpinKit's `sk-…`).
     */
    internal val FILE_SHAPES = SecretScrubber.TOKEN_SHAPES - SecretScrubber.GOOGLE_API_KEY
    private val NEEDS_RANDOM = setOf(SecretScrubber.SK_KEY, SecretScrubber.PK_RK, SecretScrubber.XAPP, SecretScrubber.TELEGRAM)

    /** Refuses a file whose name says it holds credentials. [shown] is the path the error names. */
    fun checkName(file: File, shown: String) {
        val name = file.name.lowercase()
        val ext = name.substringAfterLast('.', "")
        if (name in SECRET_NAMES || name.startsWith(".env.") || ext in SECRET_EXTENSIONS) {
            throw ToolException(
                "'$shown' looks like a secret file (keys, tokens or passwords), so nothing was uploaded. " +
                    "Move it out of the folder (or deploy only the build output folder, such as dist or public), then deploy again.",
            )
        }
    }

    /**
     * Refuses the deploy if a text file (up to [MAX_SCAN_BYTES]) holds a key shape or a [vault] value (as it is,
     * HTML-escaped or URL-encoded, like Publish's check). [shown] gives the path an error names.
     */
    fun checkContent(files: List<File>, vault: Collection<String>, shown: (File) -> String) {
        val needles = PublishPage.vaultNeedles(vault)
        for (f in files) {
            val text = textOf(f) ?: continue
            val vaultAt = needles.asSequence().map { text.indexOf(it) }.firstOrNull { it >= 0 }
            if (vaultAt != null) {
                throw ToolException(
                    "'${shown(f)}' (line ${lineOf(text, vaultAt)}) contains a key or password saved in Locus, so nothing was uploaded. " +
                        "Remove it from the file; a site should read keys from the host's environment variables, never from its files.",
                )
            }
            tokenAt(text)?.let { at ->
                throw ToolException(
                    "'${shown(f)}' (line ${lineOf(text, at)}) contains what looks like an API key or token, so nothing was uploaded. " +
                        "Remove it from the file (keep keys in the host's environment variables), or deploy only the build output folder, then deploy again.",
                )
            }
        }
    }

    /** Where the first key shape in [text] starts, or null. */
    internal fun tokenAt(text: String): Int? = FILE_SHAPES.asSequence().mapNotNull { shape ->
        shape.findAll(text).firstOrNull { m ->
            when (shape) {
                in NEEDS_RANDOM -> looksRandom(m.value)
                SecretScrubber.JWT -> isSecretJwt(m.value)
                else -> true
            }
        }?.range?.first
    }.minOrNull()

    /** Upper case, lower case and a digit: true of generated keys, false of `sk-three-bounce-delay`-style names. */
    private fun looksRandom(s: String) = s.any { it.isUpperCase() } && s.any { it.isLowerCase() } && s.any { it.isDigit() }

    private val SERVICE_ROLE = Regex(""""role"\s*:\s*"service_role"""")

    /** A JWT whose payload grants Supabase's service role (bypasses row-level security). */
    private fun isSecretJwt(jwt: String): Boolean {
        val payload = jwt.split('.').getOrNull(1)
        val json = payload?.let { runCatching { String(java.util.Base64.getUrlDecoder().decode(it.trimEnd('=')), Charsets.UTF_8) }.getOrNull() }
        return json != null && SERVICE_ROLE.containsMatchIn(json)
    }

    /** [file]'s text, or null when it's too big to scan or binary (a NUL byte: images, fonts, archives). */
    private fun textOf(file: File): String? =
        file.takeIf { it.length() <= MAX_SCAN_BYTES }?.readBytes()?.takeIf { bytes -> bytes.none { it == 0.toByte() } }?.toString(Charsets.UTF_8)

    private fun lineOf(text: String, index: Int) = 1 + (0 until index).count { text[it] == '\n' }
}
