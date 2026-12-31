package dev.locus.core.data.ssh

import dev.locus.core.model.SshHost

/** The machines the user added and how to log in to them, as [SshService] and [sshTools] need them. Read again at every use. */
interface SshMachines {
    suspend fun hosts(): List<SshHost>

    /** What is saved for the machine [id]: password, private key and passphrase, each null when there is none. */
    suspend fun credentials(id: String): Triple<String?, String?, String?>
}
