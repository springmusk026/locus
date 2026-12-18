package dev.locus.core.agent

/**
 * Writes into files that change where a client connects, what it sends, or what runs later, for
 * [NetworkCommand]: a client's config (`~/.curlrc`, `~/.wgetrc`, `~/.netrc`, httpie's, ssh's, npm's, pip's,
 * cargo's), git's config and hooks (`.git/config`, `/etc/gitconfig`, `.git/hooks/…`), a shell's startup files
 * (`~/.bashrc`, `~/.profile`, `/etc/profile.d/…`), Python's (`sitecustomize.py`, a `.pth` in site-packages,
 * `~/.pythonrc`), or the resolver's (`/etc/hosts`, `/etc/resolv.conf`, `/etc/nsswitch.conf`). After one, `curl
 * localhost` may go elsewhere, or `git status` may run a program, so a redirection into such a file, or `tee`, `cp`, `mv`, `ln`, `install`, `sed -i` or
 * `dd of=` writing one, makes the command one Locus can't read. A copy into a folder (`cp hosts /etc/`)
 * isn't seen.
 */
internal object ConfigWrites {
    /** Whether [path] is one of those files, or in a folder of them (`.git/hooks/`, `~/.ssh/`, `/etc/profile.d/`). */
    fun path(path: String): Boolean {
        val p = ShellText.plain(path)
        return ENDINGS.any { p.endsWith(it) } || INSIDE.any { it in p } || PTH.matches(p) || NAMES.contains(p.substringAfterLast('/'))
    }

    /** Whether [name] run with [args] writes one of those files. */
    fun writes(name: String, args: List<String>): Boolean = when (name) {
        "tee", "cp", "mv", "ln", "install", "rsync" -> args.any(::path)
        "sed", "gsed" -> args.any { it.startsWith("-i") || it.startsWith("--in-place") || it.startsWith("-") && !it.startsWith("--") && 'i' in it } && args.any(::path)
        "dd" -> args.any { it.startsWith("of=") && path(it.substringAfter('=')) }
        else -> false
    }

    private val ENDINGS = listOf(
        ".curlrc", "_curlrc", ".wgetrc", "wgetrc", ".netrc", "_netrc", "/etc/hosts", "/etc/resolv.conf", "/etc/nsswitch.conf", ".config/httpie/config.json",
        ".ssh/config", "/etc/ssh/ssh_config", ".gitconfig", ".npmrc", ".pip/pip.conf", "pip.conf", ".yarnrc", ".yarnrc.yml", ".git/config",
        "/etc/gitconfig", ".config/git/config", ".bashrc", ".profile", ".bash_profile", ".bash_login", ".zshrc", ".zprofile", ".zshenv", ".kshrc",
        ".mkshrc", "/etc/profile", "/etc/bash.bashrc", "/etc/environment", ".pythonrc", ".pythonrc.py", ".config/pip/pip.conf",
    )

    /** Folders where any file changes what runs or where a client connects. */
    private val INSIDE = listOf(".git/hooks/", "/etc/profile.d/", ".ssh/", ".cargo/config", "/etc/ssh/", ".config/fish/")

    /** Files Python runs at every start, wherever they are. */
    private val NAMES = setOf("sitecustomize.py", "usercustomize.py")

    /** A `.pth` file in a site-packages or dist-packages folder: its `import` lines run at every Python start. */
    private val PTH = Regex(".*/(site|dist)-packages/(.*/)?[^/]*\\.pth")
}
