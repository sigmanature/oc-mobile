package dev.minios.ocremote.data.ssh

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import dev.minios.ocremote.domain.model.CredentialMode
import dev.minios.ocremote.domain.model.RemotePlatform
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Raised when the OpenCode server password cannot be fetched over SSH. */
class OpenCodeCredentialException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Owns one SSH session per configured server and forwards a local port to the
 * OpenCode server on the other side.
 *
 * The app talks plain HTTP to `127.0.0.1:<sshLocalPort>`; the SSH session is
 * only a byte pipe. If it drops, the watcher reconnects and the HTTP/SSE
 * clients reconnect against the same local URL.
 */
@Singleton
class SshTunnelManager @Inject constructor() {
    private companion object {
        const val TAG = "SshTunnel"
        const val CONNECT_TIMEOUT_MS = 15_000
        const val WATCH_INTERVAL_MS = 5_000L
        const val MAX_RECONNECT_DELAY_MS = 30_000L
    }

    private data class Tunnel(
        val server: ServerConfig,
        @Volatile var session: Session,
        @Volatile var localPort: Int,
        @Volatile var watcher: Job? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tunnels = ConcurrentHashMap<String, Tunnel>()
    private val locks = ConcurrentHashMap<String, Any>()
    private val credentialCache = ConcurrentHashMap<String, String>()

    private fun lockFor(serverId: String): Any = locks.getOrPut(serverId) { Any() }

    /**
     * Ensure a tunnel exists and is connected. Blocking; call from an IO
     * dispatcher.
     */
    fun ensure(server: ServerConfig): Int {
        require(server.sshEnabled) { "SSH is not enabled for ${server.displayName}" }
        val host = server.sshHost?.trim().orEmpty()
        val user = server.sshUsername?.trim().orEmpty()
        require(host.isNotEmpty()) { "SSH host is empty" }
        require(user.isNotEmpty()) { "SSH username is empty" }

        tunnels[server.id]?.let { existing ->
            if (existing.session.isConnected && isLocalPortAlive(existing.localPort)) {
                return existing.localPort
            }
            close(existing)
            tunnels.remove(server.id)
        }

        synchronized(lockFor(server.id)) {
            tunnels[server.id]?.let { existing ->
                if (existing.session.isConnected && isLocalPortAlive(existing.localPort)) {
                    return existing.localPort
                }
                close(existing)
                tunnels.remove(server.id)
            }

            val (session, localPort) = open(server)
            val tunnel = Tunnel(server, session, localPort)
            tunnels[server.id] = tunnel
            tunnel.watcher = scope.launch { watch(tunnel) }
            return localPort
        }
    }

    /**
     * Resolve the OpenCode HTTP Basic password.
     *
     * A manually entered password wins. Otherwise, when SSH is enabled, the
     * app asks the remote host for the generated password over the already
     * authenticated SSH session. The value is kept in memory only.
     */
    fun openCodePassword(server: ServerConfig, forceRefresh: Boolean = false): String? {
        if (!server.sshEnabled) return server.password
        // A manually entered password is authoritative; never replace it
        // behind the user's back, even on a 401.
        if (server.credentialMode == CredentialMode.MANUAL) return server.password
        if (forceRefresh) {
            credentialCache.remove(server.id)
        } else {
            if (!server.password.isNullOrBlank()) return server.password
            credentialCache[server.id]?.let { return it }
        }

        ensure(server)
        val platform = when (server.remotePlatform) {
            RemotePlatform.AUTO -> detectPlatform(server)
            else -> server.remotePlatform
        }
        val commands = when (platform) {
            RemotePlatform.LINUX -> linuxCommands()
            RemotePlatform.WSL -> wslCommands() + windowsCommands()
            RemotePlatform.WINDOWS -> windowsCommands()
            RemotePlatform.AUTO, null -> linuxCommands() + wslCommands() + windowsCommands()
        }
        Log.i(TAG, "Credential strategy for ${server.displayName}: ${platform ?: "UNKNOWN"}")
        val failures = mutableListOf<String>()
        var lastError: Throwable? = null
        for (command in commands) {
            try {
                val output = exec(server, command)
                val candidate = output.lineSequence()
                    .map { it.trim() }
                    .lastOrNull { it.isNotEmpty() }
                if (candidate.isNullOrBlank()) continue
                if (candidate.contains("not found", ignoreCase = true)) continue
                credentialCache[server.id] = candidate
                Log.i(TAG, "Fetched opencode credential for ${server.displayName} (len=${candidate.length})")
                return candidate
            } catch (error: Throwable) {
                lastError = error
                val detail = error.message?.replace('\n', ' ')?.take(160).orEmpty()
                failures += "$command -> $detail"
                Log.w(TAG, "Credential command failed: $command -> $detail")
            }
        }
        val summary = failures.take(6).joinToString(" | ") +
            if (failures.size > 6) " | ..." else ""
        throw OpenCodeCredentialException(
            "无法自动获取 opencode 密码。$summary。" +
                "请在主机执行 opencode service get password，或手动填写密码",
            lastError,
        )
    }

    private fun detectPlatform(server: ServerConfig): RemotePlatform? = runCatching {
        val output = exec(server, "uname -s").trim().lowercase()
        when {
            output.contains("linux") -> RemotePlatform.LINUX
            output.contains("mingw") ||
                output.contains("msys") ||
                output.contains("cygwin") ||
                output.contains("windows") -> RemotePlatform.WSL
            else -> null
        }
    }.getOrNull()

    private fun linuxCommands(): List<String> = listOf(
        "sh -lc 'P=\$(command -v opencode 2>/dev/null || true); " +
            "if [ -z \"\$P\" ]; then P=\"\$HOME/.opencode/bin/opencode\"; fi; " +
            "if [ -x \"\$P\" ]; then exec \"\$P\" service get password; fi; " +
            "echo OPENCODE_NOT_FOUND >&2; exit127'",
        "opencode service get password",
        "bash -lc 'opencode service get password'",
        "bash -ic 'opencode service get password'",
        "sh -lc 'opencode service get password'",
        "~/.opencode/bin/opencode service get password",
        "bash -lc '~/.opencode/bin/opencode service get password'",
        "bash -lc '\$HOME/.opencode/bin/opencode service get password'",
        "/home/nzzhao/.opencode/bin/opencode service get password",
        "bash -lc '/home/nzzhao/.opencode/bin/opencode service get password'",
    )

    private fun wslCommands(): List<String> = listOf(
        "wsl.exe -e bash -lc 'opencode service get password'",
        "wsl.exe -e bash -ic 'opencode service get password'",
        "wsl.exe -e bash -lc '\$HOME/.opencode/bin/opencode service get password'",
        "wsl.exe -e bash -lc '~/.opencode/bin/opencode service get password'",
    )

    private fun windowsCommands(): List<String> = listOf(
        "cmd.exe /c opencode service get password",
        "powershell.exe -NoProfile -Command \"opencode service get password\"",
        "opencode.exe service get password",
    )

    private fun exec(server: ServerConfig, command: String): String {
        val tunnel = tunnels[server.id]?.takeIf { it.session.isConnected }
            ?: throw OpenCodeCredentialException("SSH 隧道未建立")
        val channel = tunnel.session.openChannel("exec") as ChannelExec
        channel.setCommand(command)
        channel.setInputStream(null)
        val stderr = ByteArrayOutputStream()
        channel.setErrStream(stderr)
        val input = channel.inputStream
        channel.connect(5_000)
        val output = input.bufferedReader().use { it.readText() }
        val exitStatus = channel.exitStatus
        channel.disconnect()
        val errorText = stderr.toString().trim()
        if (output.isBlank() && errorText.isNotBlank()) {
            throw OpenCodeCredentialException("$command: $errorText")
        }
        if (exitStatus != 0 && exitStatus != -1 && output.isBlank()) {
            throw OpenCodeCredentialException("$command: exit $exitStatus")
        }
        return output
    }

    fun stop(serverId: String) {
        synchronized(lockFor(serverId)) {
            credentialCache.remove(serverId)
            tunnels.remove(serverId)?.let(::close)
        }
    }

    fun stopAll() {
        tunnels.keys.toList().forEach(::stop)
    }

    private fun open(server: ServerConfig): Pair<Session, Int> {
        val jsch = JSch()
        val session = jsch.getSession(
            server.sshUsername?.trim(),
            server.sshHost?.trim(),
            server.sshPort.coerceIn(1, 65_535),
        )
        session.setPassword(server.sshPassword.orEmpty())
        // First version: trust the host key on first use. A future revision can
        // pin the fingerprint after the user confirms it.
        session.setConfig("StrictHostKeyChecking", "no")
        session.setConfig("PreferredAuthentications", "password,keyboard-interactive")
        session.setServerAliveInterval(CONNECT_TIMEOUT_MS)
        session.setServerAliveCountMax(3)
        session.timeout = CONNECT_TIMEOUT_MS
        session.connect(CONNECT_TIMEOUT_MS)

        val localPort = session.setPortForwardingL(
            "127.0.0.1",
            server.sshLocalPort.coerceAtLeast(1),
            server.sshRemoteHost.ifBlank { "127.0.0.1" },
            server.sshRemotePort.coerceIn(1, 65_535),
        )
        Log.i(
            TAG,
            "Tunnel ready: 127.0.0.1:$localPort -> " +
                "${server.sshRemoteHost}:${server.sshRemotePort} via " +
                "${server.sshUsername}@${server.sshHost}:${server.sshPort}",
        )
        return session to localPort
    }

    private suspend fun watch(tunnel: Tunnel) {
        var reconnectDelay = 1_000L
        while (currentCoroutineContext().isActive) {
            delay(if (tunnel.session.isConnected) WATCH_INTERVAL_MS else reconnectDelay)
            if (tunnel.session.isConnected && isLocalPortAlive(tunnel.localPort)) {
                reconnectDelay = 1_000L
                continue
            }
            if (!tunnels.containsKey(tunnel.server.id)) return
            try {
                Log.w(TAG, "SSH session lost, reconnecting ${tunnel.server.displayName}")
                close(tunnel, cancelWatcher = false)
                val (session, localPort) = open(tunnel.server)
                tunnel.session = session
                tunnel.localPort = localPort
                reconnectDelay = 1_000L
                Log.i(TAG, "SSH session restored on local port $localPort")
            } catch (error: Exception) {
                Log.e(TAG, "SSH reconnect failed", error)
                reconnectDelay = (reconnectDelay * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
            }
        }
    }

    /** A JSch session can stay "connected" while its local listener is gone. */
    private fun isLocalPortAlive(port: Int): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 500)
            true
        }
    }.getOrElse { false }

    private fun close(tunnel: Tunnel, cancelWatcher: Boolean = true) {
        if (cancelWatcher) {
            tunnel.watcher?.cancel()
            tunnel.watcher = null
        }
        runCatching { tunnel.session.disconnect() }
    }
}
