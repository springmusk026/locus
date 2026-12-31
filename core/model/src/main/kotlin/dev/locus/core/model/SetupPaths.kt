package dev.locus.core.model

/**
 * Where the user installs, repairs or removes Linux, in the app's own labels: the home screen's Workspace
 * tile opens the Workspace screen, whose Linux row opens the page with the Install button. Shared so the agent, the
 * screens and connector errors all say the same.
 */
const val LINUX_INSTALL_PATH = "Home → Workspace → Linux"

/** The Linux page's install button, as the agent and other screens quote it. */
const val LINUX_INSTALL_ACTION = "Install Linux"
