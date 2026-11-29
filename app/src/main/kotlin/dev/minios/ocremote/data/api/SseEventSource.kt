package dev.minios.ocremote.data.api

import kotlinx.coroutines.flow.Flow

/**
 * Transport seam for the SSE stream. The implementation performs exactly one
 * connection attempt; reconnect policy belongs to ServerConnectionRunner.
 */
interface SseEventSource {
    fun connectToGlobalEvents(
        conn: ServerConnection,
        directory: String? = null,
        onOpen: suspend () -> Unit = {},
    ): Flow<ScopedSseEvent>
}
