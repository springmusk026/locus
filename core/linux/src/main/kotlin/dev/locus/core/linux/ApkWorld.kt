package dev.locus.core.linux

/** Reading the packages a user added from Alpine's `/etc/apk/world`, for an update to install again. */
object ApkWorld {
    /**
     * The packages the user (or the agent) added, from the old system's `/etc/apk/world` text: what
     * isn't in [base] (the image's own). Version pins (`foo=1.2-r0`, `foo>=1`) and repository tags
     * (`foo@edge`) are dropped, since the new release has its own versions and repositories; a
     * conflict (`!foo`) and a virtual package (`.build-deps`, made by `apk add -t`) aren't packages to
     * install. Only names apk itself could have written are kept (also `so:`, `cmd:` and `pc:`
     * provides), in the order the file lists them.
     */
    fun added(world: String, base: Set<String>): List<String> = world.split(Regex("\\s+"))
        .asSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("!") && !it.startsWith(".") }
        .map { entry -> entry.substringBefore('@').let { n -> n.substring(0, n.indexOfFirst { it in "<>=~" }.takeIf { it >= 0 } ?: n.length) } }
        .filter { it.isNotEmpty() && it !in base && isPackageName(it) }
        .distinct()
        .toList()

    /** A name `apk add` can be given: apk's package-name characters, or a `so:`/`cmd:`/`pc:` provide. */
    fun isPackageName(name: String): Boolean = PACKAGE_NAME.matches(name) || PROVIDE.matches(name)

    // apk names are mostly lower case, but not all (R, R-dev).
    private val PACKAGE_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._+-]*")
    private val PROVIDE = Regex("(so|cmd|pc):[A-Za-z0-9._+-]+")
}
