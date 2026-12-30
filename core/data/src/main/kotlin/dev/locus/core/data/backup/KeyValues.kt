package dev.locus.core.data.backup

/** What a value under a credential's name may keep (#827, #833). */
internal object KeyValues {
    /** The word before a credential that says what kind it is: `Bearer …`, `Token …`, `Basic …`. */
    val SCHEMES = setOf("bearer", "basic", "token", "bot", "digest", "negotiate", "ntlm", "hoba", "mutual")

    /** What an `auth`, `session`, `code` or `key` is set to when it holds no key. */
    private val MODES = setOf(
        "none", "stdio", "oauth", "oauth2", "basic", "bearer", "digest", "token", "apikey", "api-key", "header", "query", "env",
        "true", "false", "yes", "no", "on", "off", "enabled", "disabled", "enable", "disable", "auto", "default", "required",
        "optional", "http", "https", "sse", "streamable-http", "local", "remote", "keychain", "keyring", "interactive", "browser",
        "device", "manual", "null", "new", "persistent", "ephemeral", "memory", "file",
    )

    /**
     * `$NAME` (capitals, digits, `_`) or `${NAME}`: a variable set elsewhere, which holds no key here. `$up3rS3cret` is a
     * value: arguments are passed in single quotes, where nothing expands.
     */
    private val PLACEHOLDER = Regex("""\$(?:[A-Z_][A-Z0-9_]{0,100}+|\{[A-Za-z_][A-Za-z0-9_]{0,100}+\})""")

    /** `${NAME:-default}` (or `-`, `=`, `:=`, `+`, `?`): the default can be the key itself. */
    private val WITH_DEFAULT = Regex("""\$\{([A-Za-z_][A-Za-z0-9_]{0,100}+)(:?[-=+?])([^}]{0,4000}+)\}""")

    fun isMode(value: String): Boolean = value.lowercase() in MODES

    fun isPlaceholder(value: String): Boolean = PLACEHOLDER.matches(value)

    /** [value] with a `${NAME:-default}`'s default replaced, or null when it isn't one. A default that is a variable stays. */
    fun withoutDefault(value: String): String? {
        val m = WITH_DEFAULT.matchEntire(value) ?: return null
        val (name, operator, default) = m.destructured
        return if (default.isEmpty() || isPlaceholder(default)) value else "\${$name$operator${ConnectorAddresses.REMOVED}}"
    }

    /** The name of a `${NAME:-default}`, so a standalone one is judged by it; null when [value] isn't one. */
    fun defaultsName(value: String): String? = WITH_DEFAULT.matchEntire(value)?.groupValues?.get(1)
}
