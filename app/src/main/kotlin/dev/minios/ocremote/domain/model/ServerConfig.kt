package dev.minios.ocremote.domain.model

import kotlinx.serialization.Serializable

/**
 * Where the SSH login lands. AUTO detects with `uname -s` first.
 * LINUX also covers "SSH directly into WSL"; WSL means "SSH lands on Windows,
 * OpenCode runs inside WSL"; WINDOWS means native Windows OpenCode.
 */
@Serializable
enum class RemotePlatform {
    AUTO,
    LINUX,
    WSL,
    WINDOWS,
}

/**
 * AUTO: the password is fetched over SSH and may be refreshed on a 401.
 * MANUAL: the user supplied it; never overwrite it automatically.
 */
@Serializable
enum class CredentialMode {
    AUTO,
    MANUAL,
}

/**
 * Server Configuration - stored server connection details
 */
@Serializable
data class ServerConfig(
    val id: String, // UUID
    val url: String, // e.g. http://192.168.1.100:4096
    val username: String = "opencode",
    val password: String? = null,
    val name: String? = null, // User-friendly name
    val autoConnect: Boolean = false,
    // Optional SSH tunnel. When enabled, the app connects to [url] locally and
    // forwards that local port to the OpenCode server through this SSH host.
    val sshEnabled: Boolean = false,
    val remotePlatform: RemotePlatform = RemotePlatform.AUTO,
    val sshHost: String? = null,
    val sshPort: Int = 22,
    val sshUsername: String? = null,
    val sshPassword: String? = null,
    val sshRemoteHost: String = "127.0.0.1",
    val sshRemotePort: Int = 49374,
    val sshLocalPort: Int = 49374,
    // Workspace shown first after connecting (absolute path on the server).
    val defaultDirectory: String? = null,
    val lastConnected: Long? = null,
    val isHealthy: Boolean = false,
    val credentialMode: CredentialMode = CredentialMode.AUTO
) {
    val displayName: String
        get() = name ?: url
    
    val host: String
        get() = try {
            java.net.URL(url).host
        } catch (e: Exception) {
            url.substringAfter("://").substringBefore(":")
        }
    
    val port: Int
        get() = try {
            val parsed = java.net.URL(url)
            val explicitPort = parsed.port
            if (explicitPort != -1) {
                explicitPort
            } else {
                parsed.defaultPort // 80 for http, 443 for https
            }
        } catch (e: Exception) {
            url.substringAfterLast(":").toIntOrNull() ?: 80
        }
}

/**
 * Server Health - result of health check
 */
@Serializable
data class ServerHealth(
    val healthy: Boolean,
    val version: String? = null
)
