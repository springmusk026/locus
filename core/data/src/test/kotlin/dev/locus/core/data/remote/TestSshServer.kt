package dev.locus.core.data.remote

import org.apache.sshd.common.file.nativefs.NativeFileSystemFactory
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.PublicKey
import java.security.Security

/**
 * An in-process SSH and SFTP server on a loopback port (Apache MINA SSHD), the approach of the
 * benchmark's FixtureSsh: `exec` runs the host's `/bin/sh` in [home] with HOME set, and SFTP sees the
 * host's real paths, so exec and SFTP agree. [home]'s folder must be named [USER].
 *
 * Logins: [PASSWORD]; with [keyless], any password (keyboard-interactive with an empty answer, what
 * Locus's no-credentials login sends); with [publicKey], that key. [port] 0 picks a free one; pass the
 * old port and the same [keyDir] to bring the "same machine" back after [close].
 *
 * A command's whole-second pauses are shorter than it asks for ([BriskSleep]).
 *
 * With [halfOpen], a command gets the client's input, and one whose connection ended keeps running with its input open,
 * as under a real sshd that hasn't noticed a dropped link.
 */
class TestSshServer(
    val home: File,
    private val keyDir: File,
    private val keyless: Boolean = false,
    private val publicKey: PublicKey? = null,
    port: Int = 0,
    private val halfOpen: Boolean = false,
    /** Runs as a password is let in, before the client hears of it. */
    private val onLogin: () -> Unit = {},
) : AutoCloseable {
    init {
        // A Robolectric test before this one in the same JVM leaves Conscrypt as the first security provider, unless its
        // class has ConscryptMode OFF. sshlib then hands Conscrypt's ML-KEM key to the JDK's own javax.crypto.KEM, which
        // refuses it ("unsupported key type"), and no connection gets through. Android has no javax.crypto.KEM (none up
        // to SDK 37.1): there sshlib uses its own ML-KEM.
        Security.removeProvider("Conscrypt")
    }

    private val server: SshServer = SshServer.setUpDefaultServer().apply {
        host = "127.0.0.1"
        this.port = port
        keyPairProvider = SimpleGeneratorHostKeyProvider(File(keyDir, "hostkey.ser").toPath())
        passwordAuthenticator = PasswordAuthenticator { user, password, _ -> (user == USER && (keyless || password == PASSWORD)).also { if (it) onLogin() } }
        publicKey?.let { expected -> publickeyAuthenticator = PublickeyAuthenticator { user, key, _ -> user == USER && key == expected } }
        commandFactory = CommandFactory { _, command ->
            if (refusing) throw java.io.IOException("refused by the test")
            HostCommand(command)
        }
        subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
        fileSystemFactory = NativeFileSystemFactory().apply { usersHomeDir = home.parentFile.path }
        start()
    }

    val port: Int get() = server.port

    override fun close() = server.stop(true)

    private inner class HostCommand(private val command: String) : Command {
        private lateinit var output: OutputStream
        private lateinit var error: OutputStream
        private lateinit var exit: ExitCallback

        /** Started before the client's request is answered, as OpenSSH does. SHELL is the login shell, which sshd always sets. */
        private val process: Process = ProcessBuilder("/bin/sh", "-c", command)
            .directory(home)
            .apply { environment().apply { clear(); put("HOME", home.path); put("SHELL", "/bin/sh"); put("PATH", BriskSleep.before(File(keyDir, "bin")) + (System.getenv("PATH") ?: "/usr/bin:/bin")) } }
            .start()
            .also { onStarted(command) }

        private var input: InputStream? = null

        override fun setInputStream(input: InputStream) { this.input = input }
        override fun setOutputStream(output: OutputStream) { this.output = output }
        override fun setErrorStream(error: OutputStream) { this.error = error }
        override fun setExitCallback(callback: ExitCallback) { exit = callback }

        override fun start(channel: ChannelSession, environment: Environment) {
            val p = process
            Thread({
                if (halfOpen) Thread({ feed(p) }, "test-ssh-stdin").apply { isDaemon = true }.start() else p.outputStream.close()
                val out = Thread { runCatching { if (halfOpen) passOn(p.inputStream, output) else p.inputStream.copyTo(output); output.flush() } }.apply { start() }
                val err = Thread { runCatching { if (halfOpen) passOn(p.errorStream, error) else p.errorStream.copyTo(error); error.flush() } }.apply { start() }
                val code = p.waitFor()
                out.join()
                err.join()
                runCatching { exit.onExit(code) }
            }, "test-ssh-exec").apply { isDaemon = true }.start()
        }

        /** The client's input to the program as it comes; its end is not passed on. */
        private fun feed(p: Process) {
            input?.let { runCatching { passOn(it, p.outputStream) } }
        }

        /** Each chunk of [from] sent on at once. */
        private fun passOn(from: InputStream, to: OutputStream) {
            val chunk = ByteArray(4_096)
            while (true) {
                val n = from.read(chunk)
                if (n < 0) break
                to.write(chunk, 0, n)
                to.flush()
            }
        }

        override fun destroy(channel: ChannelSession) {
            if (!halfOpen) process.destroyForcibly()
        }
    }

    /** Called with each command once its program started, before the client hears that it did. */
    @Volatile var onStarted: (command: String) -> Unit = {}

    /** From now on no command is run: each request for one is refused, while what runs goes on. */
    @Volatile var refusing = false

    companion object {
        const val USER = "builder"
        const val PASSWORD = "test-password-not-secret"
    }
}
