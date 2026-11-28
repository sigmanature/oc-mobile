package dev.minios.ocremote.data.repository

import dev.minios.ocremote.logging.AppLogger as Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerAuthenticationException
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerHealthHttpException
import dev.minios.ocremote.data.security.CredentialCipher
import dev.minios.ocremote.data.ssh.SshTunnelManager
import dev.minios.ocremote.domain.model.CredentialMode
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.ServerHealth
import dev.minios.ocremote.data.sync.SyncServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ServerRepository"
private const val SERVERS_KEY = "servers"

internal fun normalizeServerUrl(url: String): String = url.trim().trimEnd('/')

internal fun isPortableSyncServerUrl(url: String): Boolean =
    normalizeServerUrl(url) != normalizeServerUrl(LocalServerManager.LOCAL_SERVER_URL)

internal fun portableSyncServers(servers: List<ServerConfig>): List<SyncServer> = servers
    .filter { isPortableSyncServerUrl(it.url) }
    .map { SyncServer(it.id, normalizeServerUrl(it.url), it.name, it.username, it.autoConnect) }

internal fun reorderPortableServers(
    current: List<ServerConfig>,
    orderedServerIds: List<String>,
): List<ServerConfig> {
    if (current.map(ServerConfig::id).distinct().size != current.size) return current
    val byId = current.associateBy(ServerConfig::id)
    val orderedIds = orderedServerIds
        .distinct()
        .filter { id -> byId[id]?.let { isPortableSyncServerUrl(it.url) } == true }
    if (orderedIds.size < 2) return current

    val orderedServers = orderedIds.mapNotNull(byId::get).iterator()
    val orderedIdSet = orderedIds.toSet()
    return current.map { server ->
        if (server.id in orderedIdSet) orderedServers.next() else server
    }
}

internal fun reorderPortableServersIfBaseUnchanged(
    current: List<ServerConfig>,
    expectedServerIds: List<String>,
    orderedServerIds: List<String>,
): List<ServerConfig> {
    val currentPortableIds = current.filter { isPortableSyncServerUrl(it.url) }.map(ServerConfig::id)
    val currentIdSet = currentPortableIds.toSet()
    val expectedPresentIds = expectedServerIds.distinct().filter { it in currentIdSet }
    val expectedIdSet = expectedPresentIds.toSet()
    val currentExpectedIds = currentPortableIds.filter { it in expectedIdSet }
    if (currentExpectedIds != expectedPresentIds) return current
    return reorderPortableServers(current, orderedServerIds)
}

internal data class ServerMergeResult(
    val servers: List<ServerConfig>,
    val idMapping: Map<String, String>,
)

internal fun mergeSyncServers(
    current: List<ServerConfig>,
    remote: List<SyncServer>,
    passwords: Map<String, String>,
    idGenerator: () -> String = { UUID.randomUUID().toString() },
): ServerMergeResult {
    val mergedServers = current.toMutableList()
    val usedIds = current.mapTo(mutableSetOf()) { it.id }
    val idMapping = mutableMapOf<String, String>()
    remote.filter { isPortableSyncServerUrl(it.url) }.forEach { source ->
        val normalized = normalizeServerUrl(source.url)
        val existingIndex = mergedServers.indexOfFirst { normalizeServerUrl(it.url) == normalized }
        val existing = mergedServers.getOrNull(existingIndex)
        val password = passwords[source.id]
        val merged = if (existing != null) {
            existing.copy(
                url = normalized,
                name = source.name,
                username = source.username,
                autoConnect = source.autoConnect,
                password = password ?: existing.password,
            )
        } else {
            val id = source.id.takeIf { it !in usedIds } ?: idGenerator()
            usedIds += id
            ServerConfig(id, normalized, source.username, password, source.name, source.autoConnect)
        }
        if (existingIndex >= 0) mergedServers[existingIndex] = merged else mergedServers += merged
        idMapping[source.id] = merged.id
    }
    val remoteOrder = remote
        .filter { isPortableSyncServerUrl(it.url) }
        .mapNotNull { idMapping[it.id] }
    return ServerMergeResult(reorderPortableServers(mergedServers, remoteOrder), idMapping)
}

internal fun replaceSyncServers(
    current: List<ServerConfig>,
    remote: List<SyncServer>,
    passwords: Map<String, String>,
    passwordsAuthoritative: Boolean = false,
    idGenerator: () -> String = { UUID.randomUUID().toString() },
): ServerMergeResult {
    val portableRemote = remote.filter { isPortableSyncServerUrl(it.url) }
    require(portableRemote.map(SyncServer::id).distinct().size == portableRemote.size) {
        "Sync data contains duplicate server IDs"
    }
    require(portableRemote.map { normalizeServerUrl(it.url) }.distinct().size == portableRemote.size) {
        "Sync data contains duplicate server URLs"
    }
    val currentPortable = current.filter { isPortableSyncServerUrl(it.url) }
    require(currentPortable.map { normalizeServerUrl(it.url) }.distinct().size == currentPortable.size) {
        "Local data contains duplicate server URLs"
    }
    val currentByUrl = currentPortable.associateBy { normalizeServerUrl(it.url) }
    val usedIds = current.filterNot { isPortableSyncServerUrl(it.url) }.mapTo(mutableSetOf()) { it.id }
    val idMapping = mutableMapOf<String, String>()
    val replacement = portableRemote.map { source ->
        val normalized = normalizeServerUrl(source.url)
        val existing = currentByUrl[normalized]
        val id = existing?.id ?: source.id.takeIf { it !in usedIds } ?: idGenerator()
        usedIds += id
        idMapping[source.id] = id
        if (existing != null) {
            existing.copy(
                url = normalized,
                name = source.name,
                username = source.username,
                autoConnect = source.autoConnect,
                password = if (passwordsAuthoritative) passwords[source.id] else passwords[source.id] ?: existing.password,
            )
        } else {
            ServerConfig(id, normalized, source.username, passwords[source.id], source.name, source.autoConnect)
        }
    }
    val iterator = replacement.iterator()
    val servers = buildList {
        current.forEach { server ->
            if (isPortableSyncServerUrl(server.url)) {
                if (iterator.hasNext()) add(iterator.next())
            } else {
                add(server)
            }
        }
        while (iterator.hasNext()) add(iterator.next())
    }
    return ServerMergeResult(servers, idMapping)
}

data class LocalServerUpsertResult(
    val server: ServerConfig,
    val removedServerIds: List<String>,
)

internal fun upsertLocalServerConfig(
    current: List<ServerConfig>,
    localUrl: String,
    username: String,
    password: String?,
    defaultName: String,
    idGenerator: () -> String = { UUID.randomUUID().toString() },
): Pair<List<ServerConfig>, LocalServerUpsertResult> {
    val normalized = normalizeServerUrl(localUrl)
    val matches = current.filter { normalizeServerUrl(it.url) == normalized }
    if (matches.isEmpty()) {
        val server = ServerConfig(
            id = idGenerator(),
            url = normalized,
            username = username,
            password = password,
            name = defaultName,
            autoConnect = false,
        )
        return (current + server) to LocalServerUpsertResult(server, emptyList())
    }
    val canonical = matches.first()
    val merged = canonical.copy(
        url = normalized,
        username = username,
        password = password,
        name = canonical.name ?: matches.firstNotNullOfOrNull { it.name } ?: defaultName,
        autoConnect = matches.any { it.autoConnect },
        lastConnected = matches.mapNotNull { it.lastConnected }.maxOrNull(),
        isHealthy = matches.any { it.isHealthy },
    )
    val duplicateIds = matches.drop(1).map(ServerConfig::id)
    val updated = current.mapNotNull { server ->
        when (server.id) {
            canonical.id -> merged
            in duplicateIds -> null
            else -> server
        }
    }
    return updated to LocalServerUpsertResult(merged, duplicateIds)
}

/**
 * Server Repository - manages saved OpenCode servers
 * 
 * Uses DataStore to persist server configurations
 */
@Singleton
class ServerRepository @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    private val api: OpenCodeApi,
    private val json: Json,
    private val credentialCipher: CredentialCipher,
    private val sshTunnelManager: SshTunnelManager,
) {
    
    private val serversKey = stringPreferencesKey(SERVERS_KEY)
    
    /**
     * Get all saved servers as Flow
     */
    val servers: Flow<List<ServerConfig>> = dataStore.data.map { preferences ->
        val serversJson = preferences[serversKey] ?: "[]"
        try {
            decodeServers(serversJson)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decode servers", e)
            emptyList()
        }
    }
    
    /**
     * Get all servers (alias for servers Flow)
     */
    fun getAllServers(): Flow<List<ServerConfig>> = servers
    
    /**
     * Add a new server
     */
    suspend fun addServer(config: ServerConfig): ServerConfig {
        val server = config.copy(
            id = config.id.ifBlank { UUID.randomUUID().toString() },
            url = config.url.trimEnd('/'),
        )

        dataStore.edit { preferences ->
            preferences[serversKey] = encodeServers(readServers(preferences) + server)
        }

        return server
    }

    suspend fun addServer(
        url: String,
        username: String = "opencode",
        password: String? = null,
        name: String? = null,
        autoConnect: Boolean = false
    ): ServerConfig = addServer(
        ServerConfig(
            id = "",
            url = url,
            username = username,
            password = password,
            name = name,
            autoConnect = autoConnect,
        ),
    )
    
    /**
     * Update a server
     */
    suspend fun updateServer(server: ServerConfig) {
        dataStore.edit { preferences ->
            preferences[serversKey] = encodeServers(readServers(preferences).map {
                if (it.id == server.id) server else it
            })
        }
    }

    suspend fun setAutoConnect(serverId: String, autoConnect: Boolean) {
        dataStore.edit { preferences ->
            preferences[serversKey] = encodeServers(readServers(preferences).map { server ->
                if (server.id == serverId) server.copy(autoConnect = autoConnect) else server
            })
        }
    }

    suspend fun setServerOrder(expectedServerIds: List<String>, orderedServerIds: List<String>) {
        dataStore.edit { preferences ->
            val current = readServers(preferences)
            val reordered = reorderPortableServersIfBaseUnchanged(
                current = current,
                expectedServerIds = expectedServerIds,
                orderedServerIds = orderedServerIds,
            )
            if (reordered != current) {
                preferences[serversKey] = encodeServers(reordered)
            }
        }
    }
    
    /**
     * Delete a server
     */
    suspend fun deleteServer(serverId: String) {
        dataStore.edit { preferences ->
            preferences[serversKey] = encodeServers(readServers(preferences).filter { it.id != serverId })
        }
    }
    
    /**
     * Check server health
     */
    suspend fun checkHealth(server: ServerConfig): Result<ServerHealth> {
        // An SSH server is only reachable after its tunnel is up. Bring the
        // tunnel up first, then perform a real GET /api/info so a 401 or an
        // unreachable remote port is surfaced before the service starts.
        val resolvedPassword = if (server.sshEnabled) {
            runCatching {
                withContext(Dispatchers.IO) {
                    sshTunnelManager.ensure(server)
                    sshTunnelManager.openCodePassword(server)
                }
            }.getOrElse { error ->
                Log.e(TAG, "SSH tunnel/credential check failed", error)
                return Result.failure(error)
            }
        } else {
            server.password
        }
        var effectivePassword = resolvedPassword

        suspend fun attempt(password: String?): ServerHealth? =
            withTimeoutOrNull(15_000) {
                api.getHealth(ServerConnection.from(server.url, server.username, password))
            }

        suspend fun persistSuccess(health: ServerHealth, password: String?) {
            // Every screen builds its own ServerConnection from the navigation
            // arguments. Persist the resolved password (encrypted by
            // encodeServers) so session/chat requests authenticate too.
            val shouldPersistPassword =
                server.sshEnabled && server.credentialMode == CredentialMode.AUTO
            updateServer(
                server.copy(
                    isHealthy = health.healthy,
                    lastConnected = System.currentTimeMillis(),
                    password = if (shouldPersistPassword) password else server.password,
                ),
            )
        }

        return try {
            // A forwarded port whose remote side is filtered can otherwise
            // keep the UI in "connecting" for a long time.
            val health = attempt(effectivePassword)
            if (health == null) {
                updateServer(server.copy(isHealthy = false))
                return Result.failure(ServerHealthHttpException(408))
            }
            persistSuccess(health, effectivePassword)
            Result.success(health)
        } catch (e: ServerAuthenticationException) {
            if (server.sshEnabled && server.credentialMode == CredentialMode.AUTO) {
                // The generated OpenCode password can rotate. Refresh it once
                // over the already-open SSH session and retry the request.
                val refreshed = runCatching {
                    withContext(Dispatchers.IO) {
                        sshTunnelManager.ensure(server)
                        sshTunnelManager.openCodePassword(server, forceRefresh = true)
                    }
                }.getOrNull()
                if (!refreshed.isNullOrBlank() && refreshed != effectivePassword) {
                    val retry = runCatching { attempt(refreshed) }.getOrNull()
                    if (retry != null) {
                        effectivePassword = refreshed
                        persistSuccess(retry, refreshed)
                        Log.i(TAG, "OpenCode credential refreshed after HTTP 401")
                        return Result.success(retry)
                    }
                }
            }
            Log.e(TAG, "Server authentication failed", e)
            updateServer(server.copy(isHealthy = false))
            Result.failure(e)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Server health check failed", e)

            // Mark as unhealthy
            val updatedServer = server.copy(isHealthy = false)
            updateServer(updatedServer)

            Result.failure(e)
        }
    }
    
    /**
     * Check server health (alias returning boolean)
     */
    suspend fun checkServerHealth(server: ServerConfig): Boolean {
        return checkHealth(server).getOrNull()?.healthy == true
    }
    
    /**
     * Get server by ID
     */
    suspend fun getServer(serverId: String): ServerConfig? {
        return servers.firstOrNull()?.find { it.id == serverId }
    }

    suspend fun syncServersSnapshot(): List<SyncServer> = portableSyncServers(servers.firstOrNull() ?: emptyList())

    internal fun syncServersSnapshotFrom(preferences: Preferences): List<SyncServer> =
        portableSyncServers(readServers(preferences))

    internal fun serverConfigsFrom(preferences: Preferences): List<ServerConfig> = readServers(preferences)

    /** Merges by normalized URL, intentionally retaining no remote runtime fields. */
    suspend fun importSyncServers(remote: List<SyncServer>, passwords: Map<String, String>): Map<String, String> {
        var mapping = emptyMap<String, String>()
        dataStore.edit { preferences ->
            mapping = importSyncServersTo(preferences, remote, passwords)
        }
        return mapping
    }

    suspend fun upsertLocalServer(
        url: String,
        username: String,
        password: String?,
        defaultName: String,
    ): LocalServerUpsertResult {
        lateinit var result: LocalServerUpsertResult
        dataStore.edit { preferences ->
            val (servers, upsert) = upsertLocalServerConfig(
                current = readServers(preferences),
                localUrl = url,
                username = username,
                password = password,
                defaultName = defaultName,
            )
            preferences[serversKey] = encodeServers(servers)
            result = upsert
        }
        return result
    }

    internal fun importSyncServersTo(
        preferences: MutablePreferences,
        remote: List<SyncServer>,
        passwords: Map<String, String>,
    ): Map<String, String> {
        val result = mergeSyncServers(readServers(preferences), remote, passwords)
        preferences[serversKey] = encodeServers(result.servers)
        return result.idMapping
    }

    internal fun replaceSyncServersTo(
        preferences: MutablePreferences,
        remote: List<SyncServer>,
        passwords: Map<String, String>,
        passwordsAuthoritative: Boolean,
    ): Map<String, String> {
        val result = replaceSyncServers(readServers(preferences), remote, passwords, passwordsAuthoritative)
        preferences[serversKey] = encodeServers(result.servers)
        return result.idMapping
    }
    
    // ============ Private ============
    
    private fun decodeServers(encoded: String): List<ServerConfig> = runCatching {
        json.decodeFromString<List<ServerConfig>>(encoded).map { server ->
            server.copy(
                password = credentialCipher.decrypt(server.password),
                sshPassword = credentialCipher.decrypt(server.sshPassword),
            )
        }
    }.getOrElse {
        Log.e(TAG, "Failed to decode servers", it)
        emptyList()
    }

    private fun encodeServers(servers: List<ServerConfig>): String = json.encodeToString(
        servers.map { server ->
            server.copy(
                password = credentialCipher.encrypt(server.password),
                sshPassword = credentialCipher.encrypt(server.sshPassword),
            )
        },
    )

    private fun readServers(preferences: Preferences): List<ServerConfig> {
        return preferences[serversKey]?.let(::decodeServers).orEmpty()
    }
}
